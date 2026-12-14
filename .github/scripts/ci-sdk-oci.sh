#!/usr/bin/env bash
# Minimal OCI Registry v2 client for storing and fetching VaultMapper's permanent
# ABI-stripped .ci-sdk archive on GHCR (ghcr.io/<owner>/<repo>/ci-sdk:<tag>) using curl + jq.
# Unlike actions/cache (7-day eviction) or cron keepalives (60-day disablement), GHCR OCI
# artifacts never expire even across months between releases.

set -euo pipefail

oci_repo() {
  printf '%s/ci-sdk' "$(printf '%s' "$GITHUB_REPOSITORY" | tr '[:upper:]' '[:lower:]')"
}

sdk_tag() {
  local hash
  hash="$({
    cat build.gradle gradle/wrapper/gradle-wrapper.properties .github/scripts/CiBuild.java
    grep -v '^mod_version=' gradle.properties
  } | sha256sum | cut -d' ' -f1)"
  printf 'v2-%s' "${hash:0:16}"
}

oci_token() {
  local scope="$1"
  local repo
  repo="$(oci_repo)"
  local url="https://ghcr.io/token?service=ghcr.io&scope=repository:${repo}:${scope}"
  local resp=""
  if [ -n "${GH_TOKEN:-}" ]; then
    resp="$(curl -fsS -u "${GITHUB_ACTOR:-x-access-token}:${GH_TOKEN}" "$url" 2>/dev/null || true)"
  fi
  if [ -z "$resp" ] && [ "$scope" = "pull" ]; then
    resp="$(curl -fsS "$url" 2>/dev/null || true)"
  fi
  jq -r '.token // empty' <<<"$resp"
}

oci_exists() {
  local tag="$1"
  local token="${2:-$(oci_token pull)}"
  [ -n "$token" ] || return 1
  local repo code
  repo="$(oci_repo)"
  code="$(curl -sS -o /dev/null -w '%{http_code}' -I \
    -H "Authorization: Bearer $token" \
    -H "Accept: application/vnd.oci.image.manifest.v1+json" \
    "https://ghcr.io/v2/${repo}/manifests/${tag}")"
  [ "$code" = "200" ]
}

oci_pull() {
  local tag="$1"
  local token="${2:-$(oci_token pull)}"
  [ -n "$token" ] || return 1
  local repo manifest_file code digest
  repo="$(oci_repo)"
  manifest_file="${RUNNER_TEMP:-/tmp}/oci-manifest-${tag}.json"
  code="$(curl -sS -o "$manifest_file" -w '%{http_code}' \
    -H "Authorization: Bearer $token" \
    -H "Accept: application/vnd.oci.image.manifest.v1+json" \
    "https://ghcr.io/v2/${repo}/manifests/${tag}")"
  if [ "$code" != "200" ]; then
    rm -f "$manifest_file"
    return 1
  fi
  digest="$(jq -r '.layers[0].digest // empty' "$manifest_file")"
  rm -f "$manifest_file"
  [ -n "$digest" ] || return 1

  curl -fsSL \
    -H "Authorization: Bearer $token" \
    "https://ghcr.io/v2/${repo}/blobs/${digest}" \
    | tar -xf - --use-compress-program="zstd -d"
}

_oci_upload_blob() {
  local repo="$1" token="$2" digest="$3" file="$4" ctype="$5"
  local code hdr loc sep
  code="$(curl -sS -o /dev/null -w '%{http_code}' -I \
    -H "Authorization: Bearer $token" \
    "https://ghcr.io/v2/${repo}/blobs/${digest}")"
  if [ "$code" = "200" ]; then
    return 0
  fi

  hdr="${RUNNER_TEMP:-/tmp}/oci-upload-$$.hdr"
  code="$(curl -sS -D "$hdr" -o /dev/null -w '%{http_code}' -X POST \
    -H "Authorization: Bearer $token" \
    "https://ghcr.io/v2/${repo}/blobs/uploads/")"
  if [ "$code" != "202" ]; then
    echo "::warning::GHCR blob upload init returned HTTP $code" >&2
    rm -f "$hdr"
    return 1
  fi
  loc="$(awk 'tolower($1)=="location:" {sub(/\r$/,"",$2); print $2; exit}' "$hdr")"
  rm -f "$hdr"
  case "$loc" in
    /*) loc="https://ghcr.io${loc}" ;;
  esac
  sep='?'
  case "$loc" in *\?*) sep='&' ;; esac

  curl -fsS -o /dev/null -X PUT \
    -H "Authorization: Bearer $token" \
    -H "Content-Type: ${ctype}" \
    --data-binary "@${file}" \
    "${loc}${sep}digest=${digest}"
}

oci_push() {
  local tag="$1"
  local repo token archive cfg_file cfg_digest cfg_size layer_digest layer_size manifest
  repo="$(oci_repo)"
  token="$(oci_token "pull,push")"
  if [ -z "$token" ]; then
    echo "::warning::Could not obtain GHCR push token" >&2
    return 1
  fi

  archive="${RUNNER_TEMP:-/tmp}/ci-sdk-${tag}.tzst"
  tar -cf "$archive" --use-compress-program="zstd -19 -T0" .ci-sdk
  layer_size="$(wc -c < "$archive" | tr -d ' ')"
  layer_digest="sha256:$(sha256sum "$archive" | cut -d' ' -f1)"

  cfg_file="${RUNNER_TEMP:-/tmp}/ci-sdk-cfg.json"
  printf '{}' > "$cfg_file"
  cfg_size=2
  cfg_digest="sha256:$(sha256sum "$cfg_file" | cut -d' ' -f1)"

  _oci_upload_blob "$repo" "$token" "$cfg_digest" "$cfg_file" "application/vnd.oci.image.config.v1+json"
  _oci_upload_blob "$repo" "$token" "$layer_digest" "$archive" "application/octet-stream"

  manifest="$(jq -cn \
    --arg cfg_digest "$cfg_digest" \
    --argjson cfg_size "$cfg_size" \
    --arg layer_digest "$layer_digest" \
    --argjson layer_size "$layer_size" \
    --arg source "https://github.com/${GITHUB_REPOSITORY}" \
    '{
      schemaVersion: 2,
      mediaType: "application/vnd.oci.image.manifest.v1+json",
      config: {
        mediaType: "application/vnd.oci.image.config.v1+json",
        digest: $cfg_digest,
        size: $cfg_size
      },
      layers: [{
        mediaType: "application/vnd.oci.image.layer.v1.tar+zstd",
        digest: $layer_digest,
        size: $layer_size,
        annotations: {
          "org.opencontainers.image.title": "ci-sdk.tar.zst"
        }
      }],
      annotations: {
        "org.opencontainers.image.source": $source,
        "org.opencontainers.image.description": "Prebuilt ABI-stripped CI toolchain SDK for VaultMapper"
      }
    }')"

  curl -fsS -o /dev/null -X PUT \
    -H "Authorization: Bearer $token" \
    -H "Content-Type: application/vnd.oci.image.manifest.v1+json" \
    --data "$manifest" \
    "https://ghcr.io/v2/${repo}/manifests/${tag}"

  rm -f "$archive" "$cfg_file"
  echo "Stored permanent CI SDK ghcr.io/${repo}:${tag} ($(( layer_size / 1048576 )) MiB)"
}

case "${1:-}" in
  repo)   oci_repo ;;
  tag)    sdk_tag ;;
  token)  oci_token "${2:-pull}" ;;
  exists) oci_exists "$2" "${3:-}" ;;
  pull)   oci_pull "$2" "${3:-}" ;;
  push)   oci_push "$2" ;;
  *)
    echo "Usage: $0 {repo|tag|token|exists|pull|push} ..." >&2
    exit 2
    ;;
esac
