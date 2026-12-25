#!/usr/bin/env bash
set -euo pipefail

runtime_version="1.30.12"
source_commit="bd7a9fccb22c82e7a19a6353a58e2054e22e4777"
archive_sha256="6ca839c7109048a6a56fea61f221116496b47b38b9c58a60b50e38c937a99c16"
archive_name="cortex-runtime-${runtime_version}.zip"
archive_url="https://github.com/ssfuisu/cortex/releases/download/v${runtime_version}/${archive_name}"
output_directory="${1:?Cortex jniLibs output directory is required}"
asset_directory="${2:?Cortex assets output directory is required}"
download_directory="$(dirname "$output_directory")/cortex-download"
archive="${download_directory}/${archive_name}"

mkdir -p "$download_directory"
if [[ ! -f "$archive" ]]; then
  curl --fail --location --retry 3 --output "$archive.part" "$archive_url"
  mv "$archive.part" "$archive"
fi
printf '%s  %s\n' "$archive_sha256" "$archive" | sha256sum --check --status || {
  rm -f "$archive"
  echo "Cortex v${runtime_version} release archive failed pinned SHA-256 verification." >&2
  exit 1
}

case "${CORTEX_VERIFY_ATTESTATION:-false}" in
  true)
    command -v gh >/dev/null || {
      echo "GitHub CLI is required for Cortex provenance verification." >&2
      exit 1
    }
    gh attestation verify "$archive" \
      --repo ssfuisu/cortex \
      --signer-workflow ssfuisu/cortex/.github/workflows/build-release.yml \
      --source-ref "refs/tags/v${runtime_version}" \
      --source-digest "$source_commit"
    ;;
  false)
    echo "Cortex provenance attestation was not requested; pinned SHA-256 was verified." >&2
    ;;
  *)
    echo "CORTEX_VERIFY_ATTESTATION must be exactly true or false." >&2
    exit 1
    ;;
esac

rm -rf "$output_directory" "$asset_directory"
mkdir -p "$output_directory/arm64-v8a" "$asset_directory/cortex-runtime"
python3 - "$archive" "$output_directory/arm64-v8a" "$asset_directory/cortex-runtime" <<'PY'
import hashlib
import os
import sys
import zipfile

archive, library_directory, asset_directory = sys.argv[1:]
prefix = "cortex-runtime-1.30.12/jniLibs/arm64-v8a/"
names = (
    "libcortex-run.so",
    "libcortex-exec.so",
    "libcortex-hook.so",
)
with zipfile.ZipFile(archive) as package:
    bad_member = package.testzip()
    if bad_member:
        raise SystemExit(f"Invalid Cortex ZIP member: {bad_member}")
    for name in names:
        member = prefix + name
        try:
            content = package.read(member)
        except KeyError as error:
            raise SystemExit(f"Required Cortex ARM64 runtime component missing: {member}") from error
        if not content:
            raise SystemExit(f"Required Cortex runtime component is empty: {member}")
        destination = os.path.join(library_directory, name)
        with open(destination, "wb") as output:
            output.write(content)
        os.chmod(destination, 0o755)
        print(f"{hashlib.sha256(content).hexdigest()}  {name}")
        with open(os.path.join(asset_directory, "SHA256SUMS"), "a", encoding="ascii") as sums:
            sums.write(f"{hashlib.sha256(content).hexdigest()}  {name}\n")

with open(os.path.join(asset_directory, "VERSION.txt"), "w", encoding="ascii") as version:
    version.write("Cortex v1.30.12\n")
PY

for library in "$output_directory"/arm64-v8a/libcortex-{run,exec,hook}.so; do
  readelf -h "$library" | grep -Eq 'Machine:[[:space:]]+AArch64' || {
    echo "Cortex runtime component is not ARM64: $library" >&2
    exit 1
  }
done
