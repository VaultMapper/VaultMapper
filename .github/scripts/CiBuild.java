import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Single-JVM in-memory CI builder for VaultMapper.
 *
 * Uses the ABI-stripped cached SDK exported by Gradle's {@code exportCiToolchain} task to run:
 *   1. Indexed Mixin TSRG subset extraction (~5ms) + background SpecialSource full-mapping preload
 *   2. In-memory {@code javac} with Mixin AP (reusing precompiled/pre-reobfuscated proto classes when unchanged)
 *   3. In-memory SpecialSource ASM remapping on freshly compiled classes only
 *   4. Direct ForgeGradle-compatible jarJar assembly into {@code build/libs/<modid>-<version>.jar}
 */
public final class CiBuild {
    private static final DateTimeFormatter MANIFEST_TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ");
    private static final Pattern IMPORT_PAT =
            Pattern.compile("^\\s*import\\s+(?:static\\s+)?([a-zA-Z0-9_$.]+)\\s*;", Pattern.MULTILINE);
    private static final Pattern DESC_PAT =
            Pattern.compile("L([a-zA-Z0-9_$/]+);");

    private static final class MemClass extends SimpleJavaFileObject {
        final String relPath;
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);

        MemClass(String className, Kind kind) {
            super(URI.create("mem:///" + className.replace('.', '/') + kind.extension), kind);
            this.relPath = className.replace('.', '/') + kind.extension;
        }

        @Override
        public OutputStream openOutputStream() {
            return baos;
        }
    }

    private static final class MemFileManager extends ForwardingJavaFileManager<StandardJavaFileManager> {
        final Map<String, MemClass> classes = new ConcurrentHashMap<>();

        MemFileManager(StandardJavaFileManager fm) {
            super(fm);
        }

        @Override
        public JavaFileObject getJavaFileForOutput(
                Location loc, String className, JavaFileObject.Kind kind, javax.tools.FileObject sibling)
                throws IOException {
            if (loc == StandardLocation.CLASS_OUTPUT && kind == JavaFileObject.Kind.CLASS) {
                MemClass mc = new MemClass(className, kind);
                classes.put(mc.relPath, mc);
                return mc;
            }
            return super.getJavaFileForOutput(loc, className, kind, sibling);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 5) {
            System.err.println("Usage: CiBuild <sdkDir> <projectDir> <version> <modid> <projectName>");
            System.exit(2);
        }

        long tStart = System.nanoTime();
        Path sdk = Path.of(args[0]).toAbsolutePath();
        Path project = Path.of(args[1]).toAbsolutePath();
        String version = args[2];
        String modid = args[3];
        String projectName = args[4];

        Path buildDir = project.resolve("build/ci-build");
        Files.createDirectories(buildDir);

        List<Path> cpJars = listJars(sdk.resolve("cp"));
        List<Path> apJars = listJars(sdk.resolve("ap"));
        Path fullTsrg = sdk.resolve("mcp-to-srg.tsrg");
        Path tsrgIdx = sdk.resolve("mcp-to-srg.idx");

        // Isolated URLClassLoader for SpecialSource + bundled ASM (never pollutes javac AP!)
        URLClassLoader ssCl = new URLClassLoader(
                new URL[]{sdk.resolve("specialsource.jar").toUri().toURL()},
                ClassLoader.getPlatformClassLoader());

        // Preload full SpecialSource mappings & cp/all.jar index on a background thread while javac runs
        ExecutorService exec = Executors.newSingleThreadExecutor();
        Future<Object[]> ssFuture = exec.submit(() -> {
            long ts0 = System.nanoTime();
            Class<?> jarMappingCls = ssCl.loadClass("net.md_5.specialsource.JarMapping");
            Class<?> jarCls = ssCl.loadClass("net.md_5.specialsource.Jar");
            Class<?> jointProvCls = ssCl.loadClass("net.md_5.specialsource.provider.JointProvider");
            Class<?> jarProvCls = ssCl.loadClass("net.md_5.specialsource.provider.JarProvider");
            Class<?> inhProvCls = ssCl.loadClass("net.md_5.specialsource.provider.InheritanceProvider");
            Class<?> clProvCls = ssCl.loadClass("net.md_5.specialsource.provider.ClassLoaderProvider");

            Object mapping = jarMappingCls.getDeclaredConstructor().newInstance();
            jarMappingCls.getMethod("loadMappings", File.class).invoke(mapping, fullTsrg.toFile());

            List<File> cpFiles = new ArrayList<>(cpJars.size());
            for (Path j : cpJars) cpFiles.add(j.toFile());
            Object libJar = jarCls.getMethod("init", List.class).invoke(null, cpFiles);

            Object joint = jointProvCls.getDeclaredConstructor().newInstance();
            Method addProv = jointProvCls.getMethod("add", inhProvCls);
            addProv.invoke(joint, jarProvCls.getDeclaredConstructor(jarCls).newInstance(libJar));
            addProv.invoke(joint, clProvCls.getDeclaredConstructor(ClassLoader.class)
                    .newInstance(ClassLoader.getPlatformClassLoader()));
            return new Object[]{mapping, libJar, joint, System.nanoTime() - ts0};
        });

        Path srcJava = project.resolve("src/main/java");
        List<Path> allJava = listFiles(srcJava, ".java");

        Path protoJar = sdk.resolve("proto.jar");
        Path protoHashFile = sdk.resolve("proto.sha256");
        Path protoSrcDir = srcJava.resolve("com/nodiumhosting/vaultmapper/proto");

        List<Path> compileSources = allJava;
        boolean useCachedProto = false;
        if (Files.isRegularFile(protoJar) && Files.isRegularFile(protoHashFile) && Files.isDirectory(protoSrcDir)) {
            if (hashDir(protoSrcDir).equals(Files.readString(protoHashFile, StandardCharsets.UTF_8).trim())) {
                useCachedProto = true;
                compileSources = new ArrayList<>(allJava.size());
                for (Path p : allJava) {
                    if (!p.startsWith(protoSrcDir)) compileSources.add(p);
                }
            }
        }

        // Extract only @Mixin target + transitive supertype mappings for Mixin AP (~5ms via tsrg index)
        Path mixinTsrg = buildDir.resolve("mixin-subset.tsrg");
        boolean usedSubset = buildMixinSubsetTsrg(compileSources, cpJars, fullTsrg, tsrgIdx, mixinTsrg, ssCl);
        long tFilter = System.nanoTime();

        List<String> cpEntries = new ArrayList<>(cpJars.size() + 1);
        if (useCachedProto) cpEntries.add(protoJar.toString());
        for (Path j : cpJars) cpEntries.add(j.toString());

        List<String> apEntries = new ArrayList<>(apJars.size());
        for (Path j : apJars) apEntries.add(j.toString());

        Path outRefmap = buildDir.resolve(modid + ".refmap.json");
        Path outMappings = buildDir.resolve("compileJava-mappings.tsrg");

        MemFileManager memFm = runJavac(compileSources, cpEntries, apEntries,
                usedSubset ? mixinTsrg : fullTsrg, outRefmap, outMappings);
        if (memFm == null && usedSubset) {
            System.err.println("Subset TSRG compile failed; retrying with full mcp-to-srg.tsrg");
            memFm = runJavac(compileSources, cpEntries, apEntries, fullTsrg, outRefmap, outMappings);
        }
        if (memFm == null) {
            exec.shutdownNow();
            ssCl.close();
            System.exit(1);
        }
        long tJavac = System.nanoTime();

        Object[] ssState = ssFuture.get();
        exec.shutdown();
        Object mapping = ssState[0];
        Closeable libJar = (Closeable) ssState[1];
        Object joint = ssState[2];
        long ssPreloadNs = (Long) ssState[3];
        long tWaitSs = System.nanoTime();

        // Package freshly compiled app classes for SpecialSource JarProvider/JarRepo (~280 KB)
        List<String> sortedRelPaths = new ArrayList<>(memFm.classes.keySet());
        Collections.sort(sortedRelPaths);
        Path unobfJar = buildDir.resolve("unobf.jar");
        try (ZipOutputStream zos = new ZipOutputStream(
                new BufferedOutputStream(Files.newOutputStream(unobfJar), 65536))) {
            zos.setLevel(Deflater.NO_COMPRESSION);
            for (String rel : sortedRelPaths) {
                zos.putNextEntry(new ZipEntry(rel));
                memFm.classes.get(rel).baos.writeTo(zos);
                zos.closeEntry();
            }
        }

        // In-memory ASM remapping (skips pre-reobfuscated proto.jar and avoids writing reobf.jar)
        Map<String, byte[]> remapped = new LinkedHashMap<>(sortedRelPaths.size() * 2);
        try {
            Class<?> jarMappingCls = ssCl.loadClass("net.md_5.specialsource.JarMapping");
            Class<?> jarRemapperCls = ssCl.loadClass("net.md_5.specialsource.JarRemapper");
            Class<?> jarCls = ssCl.loadClass("net.md_5.specialsource.Jar");
            Class<?> jointProvCls = ssCl.loadClass("net.md_5.specialsource.provider.JointProvider");
            Class<?> jarProvCls = ssCl.loadClass("net.md_5.specialsource.provider.JarProvider");
            Class<?> inhProvCls = ssCl.loadClass("net.md_5.specialsource.provider.InheritanceProvider");
            Class<?> jarRepoCls = ssCl.loadClass("net.md_5.specialsource.repo.JarRepo");
            Class<?> classRepoCls = ssCl.loadClass("net.md_5.specialsource.repo.ClassRepo");

            if (Files.isRegularFile(outMappings)) {
                jarMappingCls.getMethod("loadMappings", File.class).invoke(mapping, outMappings.toFile());
            }

            Object inJar = jarCls.getMethod("init", File.class).invoke(null, unobfJar.toFile());
            try {
                jointProvCls.getMethod("add", inhProvCls).invoke(joint,
                        jarProvCls.getDeclaredConstructor(jarCls).newInstance(inJar));
                jarMappingCls.getMethod("setFallbackInheritanceProvider", inhProvCls).invoke(mapping, joint);

                Object repo = jarRepoCls.getDeclaredConstructor(jarCls).newInstance(inJar);
                Object remapper = jarRemapperCls.getDeclaredConstructor(jarMappingCls).newInstance(mapping);
                Method remapClass = jarRemapperCls.getMethod("remapClassFile", byte[].class, classRepoCls);
                for (String rel : sortedRelPaths) {
                    byte[] raw = memFm.classes.get(rel).baos.toByteArray();
                    remapped.put(rel, (byte[]) remapClass.invoke(remapper, raw, repo));
                }
            } finally {
                ((Closeable) inJar).close();
            }
        } finally {
            libJar.close();
            ssCl.close();
        }
        long tReobf = System.nanoTime();

        Path libsDir = project.resolve("build/libs");
        Files.createDirectories(libsDir);
        Path finalJar = libsDir.resolve(modid + "-" + version + ".jar");
        assembleReleaseJar(finalJar, remapped, useCachedProto ? protoJar : null,
                outRefmap, project, sdk.resolve("jarjar"), version, modid, projectName);
        long tEnd = System.nanoTime();

        System.out.printf("Built %s in %.2fs (filter=%.3fs, javac=%.2fs [cachedProto=%s], ssWait=%.2fs [bg=%.2fs], remap=%.2fs, jar=%.2fs)%n",
                finalJar.getFileName(),
                (tEnd - tStart) / 1e9,
                (tFilter - tStart) / 1e9,
                (tJavac - tFilter) / 1e9,
                useCachedProto,
                (tWaitSs - tJavac) / 1e9,
                ssPreloadNs / 1e9,
                (tReobf - tWaitSs) / 1e9,
                (tEnd - tReobf) / 1e9);
    }

    private static boolean buildMixinSubsetTsrg(
            List<Path> sources, List<Path> cpJars, Path fullTsrg, Path tsrgIdx, Path outTsrg, ClassLoader asmCl) {
        try {
            if (!Files.isRegularFile(tsrgIdx)) return false;
            Set<String> seeds = new HashSet<>();
            for (Path p : sources) {
                String text = Files.readString(p, StandardCharsets.UTF_8);
                if (!text.contains("@Mixin")) continue;
                Matcher im = IMPORT_PAT.matcher(text);
                while (im.find()) {
                    String sym = im.group(1);
                    if (sym.endsWith(".*")) continue;
                    seeds.add(sym.replace('.', '/'));
                    int lastDot = sym.lastIndexOf('.');
                    if (lastDot > 0) seeds.add(sym.substring(0, lastDot).replace('.', '/'));
                }
                Matcher dm = DESC_PAT.matcher(text);
                while (dm.find()) {
                    seeds.add(dm.group(1));
                }
            }
            if (seeds.isEmpty()) return false;

            Class<?> crCls = asmCl.loadClass("org.objectweb.asm.ClassReader");
            var crCtor = crCls.getConstructor(byte[].class);
            Method getSuper = crCls.getMethod("getSuperName");
            Method getIfaces = crCls.getMethod("getInterfaces");

            Set<String> keep = new HashSet<>(seeds);
            Deque<String> queue = new ArrayDeque<>(seeds);
            List<ZipFile> zfs = new ArrayList<>(cpJars.size());
            try {
                for (Path j : cpJars) zfs.add(new ZipFile(j.toFile()));
                while (!queue.isEmpty()) {
                    String cls = queue.poll();
                    String entryName = cls + ".class";
                    for (ZipFile zf : zfs) {
                        ZipEntry e = zf.getEntry(entryName);
                        if (e == null) continue;
                        byte[] bytes;
                        try (InputStream is = zf.getInputStream(e)) {
                            bytes = is.readAllBytes();
                        }
                        Object cr = crCtor.newInstance((Object) bytes);
                        String sup = (String) getSuper.invoke(cr);
                        if (sup != null && !sup.startsWith("java/") && keep.add(sup)) queue.add(sup);
                        String[] ifaces = (String[]) getIfaces.invoke(cr);
                        if (ifaces != null) {
                            for (String iface : ifaces) {
                                if (!iface.startsWith("java/") && keep.add(iface)) queue.add(iface);
                            }
                        }
                        break;
                    }
                }
            } finally {
                for (ZipFile zf : zfs) zf.close();
            }

            // Read precomputed byte offsets from mcp-to-srg.idx and copy only matching class blocks
            Map<String, long[]> index = new HashMap<>(8192);
            for (String line : Files.readAllLines(tsrgIdx, StandardCharsets.UTF_8)) {
                int t1 = line.indexOf('\t');
                if (t1 <= 0) continue;
                String cls = line.substring(0, t1);
                if (!keep.contains(cls)) continue;
                int t2 = line.indexOf('\t', t1 + 1);
                long off = Long.parseLong(line.substring(t1 + 1, t2));
                long len = Long.parseLong(line.substring(t2 + 1));
                index.put(cls, new long[]{off, len});
            }
            if (index.isEmpty()) return false;

            try (RandomAccessFile raf = new RandomAccessFile(fullTsrg.toFile(), "r");
                 OutputStream os = new BufferedOutputStream(Files.newOutputStream(outTsrg), 32768)) {
                List<long[]> spans = new ArrayList<>(index.values());
                spans.sort((a, b) -> Long.compare(a[0], b[0]));
                byte[] buf = new byte[16384];
                for (long[] span : spans) {
                    raf.seek(span[0]);
                    long rem = span[1];
                    while (rem > 0) {
                        int n = raf.read(buf, 0, (int) Math.min(buf.length, rem));
                        if (n <= 0) break;
                        os.write(buf, 0, n);
                        rem -= n;
                    }
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static MemFileManager runJavac(
            List<Path> sources,
            List<String> cpEntries,
            List<String> apEntries,
            Path tsrg,
            Path outRefmap,
            Path outMappings
    ) throws IOException {
        Files.deleteIfExists(outRefmap);
        Files.deleteIfExists(outMappings);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("System JavaCompiler unavailable (JDK 17 required)");
        }
        StandardJavaFileManager stdFm = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8);
        MemFileManager memFm = new MemFileManager(stdFm);
        List<String> opts = List.of(
                "-g", "-encoding", "UTF-8",
                "-cp", String.join(File.pathSeparator, cpEntries),
                "-processorpath", String.join(File.pathSeparator, apEntries),
                "-AmappingTypes=tsrg",
                "-AreobfTsrgFile=" + tsrg,
                "-AoutRefMapFile=" + outRefmap,
                "-AoutTsrgFile=" + outMappings,
                "-AdefaultObfuscationEnv=searge"
        );
        Iterable<? extends JavaFileObject> units = stdFm.getJavaFileObjectsFromPaths(sources);
        Boolean ok = compiler.getTask(null, memFm, null, opts, null, units).call();
        memFm.close();
        return Boolean.TRUE.equals(ok) ? memFm : null;
    }

    private static void assembleReleaseJar(
            Path finalJar,
            Map<String, byte[]> remappedClasses,
            Path preReobfProtoJar,
            Path outRefmap,
            Path project,
            Path jarjarDir,
            String version,
            String modid,
            String projectName
    ) throws IOException {
        Manifest manifest = new Manifest();
        Attributes attrs = manifest.getMainAttributes();
        attrs.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attrs.putValue("Specification-Title", modid);
        attrs.putValue("Specification-Vendor", modid + "nodium");
        attrs.putValue("Specification-Version", "1");
        attrs.putValue("Implementation-Title", projectName);
        attrs.putValue("Implementation-Version", version);
        attrs.putValue("Implementation-Vendor", modid + "nodium");
        attrs.putValue("Implementation-Timestamp", ZonedDateTime.now(ZoneOffset.UTC).format(MANIFEST_TS));
        attrs.putValue("MixinConfigs", modid + ".mixins.json");

        Set<String> seen = new HashSet<>();
        seen.add("META-INF/");
        seen.add("META-INF/MANIFEST.MF");

        try (JarOutputStream jos = new JarOutputStream(
                new BufferedOutputStream(Files.newOutputStream(finalJar), 65536), manifest)) {
            jos.setLevel(Deflater.BEST_SPEED);

            for (var entry : remappedClasses.entrySet()) {
                if (!seen.add(entry.getKey())) continue;
                jos.putNextEntry(new ZipEntry(entry.getKey()));
                jos.write(entry.getValue());
                jos.closeEntry();
            }

            if (preReobfProtoJar != null && Files.isRegularFile(preReobfProtoJar)) {
                try (ZipFile pz = new ZipFile(preReobfProtoJar.toFile())) {
                    var entries = pz.entries();
                    while (entries.hasMoreElements()) {
                        ZipEntry e = entries.nextElement();
                        if (e.isDirectory() || !seen.add(e.getName())) continue;
                        jos.putNextEntry(new ZipEntry(e.getName()));
                        try (InputStream is = pz.getInputStream(e)) {
                            is.transferTo(jos);
                        }
                        jos.closeEntry();
                    }
                }
            }

            if (Files.isRegularFile(outRefmap)) {
                String refName = modid + ".refmap.json";
                if (seen.add(refName)) {
                    jos.putNextEntry(new ZipEntry(refName));
                    Files.copy(outRefmap, jos);
                    jos.closeEntry();
                }
            }

            for (String resRel : List.of("src/main/resources", "src/generated/resources")) {
                Path resDir = project.resolve(resRel);
                if (!Files.isDirectory(resDir)) continue;
                for (Path f : listFiles(resDir, null)) {
                    String rel = resDir.relativize(f).toString().replace('\\', '/');
                    if (!seen.add(rel)) continue;
                    jos.putNextEntry(new ZipEntry(rel));
                    Files.copy(f, jos);
                    jos.closeEntry();
                }
            }

            if (Files.isDirectory(jarjarDir)) {
                for (Path f : listFiles(jarjarDir, null)) {
                    String name = "META-INF/jarjar/" + f.getFileName();
                    if (!seen.add(name)) continue;
                    jos.putNextEntry(new ZipEntry(name));
                    Files.copy(f, jos);
                    jos.closeEntry();
                }
            }
        }
    }

    private static List<Path> listJars(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (var s = Files.list(dir)) {
            return s.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".jar"))
                    .sorted()
                    .toList();
        }
    }

    private static List<Path> listFiles(Path dir, String suffix) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (var s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> suffix == null || p.toString().endsWith(suffix))
                    .sorted()
                    .toList();
        }
    }

    private static String hashDir(Path dir) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (Path f : listFiles(dir, ".java")) {
            md.update(dir.relativize(f).toString().replace('\\', '/').getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(Files.readAllBytes(f));
            md.update((byte) 0);
        }
        StringBuilder sb = new StringBuilder(64);
        for (byte b : md.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
