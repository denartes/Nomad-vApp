#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-2.0-only
# Copyright (C) 2026 denartes
set -euo pipefail

output_dir="${1:?output directory is required}"
compiler="${AARCH64_LINUX_CC:-aarch64-linux-gnu-gcc}"
source_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/../app/src/linuxProbe" && pwd)"
asset_dir="$output_dir/assets"
mkdir -p "$output_dir" "$asset_dir"

if ! command -v "$compiler" >/dev/null 2>&1; then
  echo "Required pinned ARM64 Linux cross-compiler is missing: $compiler" >&2
  exit 1
fi

compiler_version="$("$compiler" -dumpfullversion)"
if [[ "$compiler_version" != "13.3.0" ]]; then
  echo "Expected ARM64 cross-compiler 13.3.0; found $compiler_version" >&2
  exit 1
fi

export SOURCE_DATE_EPOCH=0
"$compiler" --version | head -n 1 >"$output_dir/compiler.txt"
dpkg-query -W -f='${Package}=${Version}\n' \
  gcc-aarch64-linux-gnu gcc-13-aarch64-linux-gnu cpp-13-aarch64-linux-gnu \
  gcc-13-aarch64-linux-gnu-base gcc-13-cross-base gcc-14-cross-base \
  libgcc-13-dev-arm64-cross libgcc-s1-arm64-cross binutils-aarch64-linux-gnu \
  libc6-dev-arm64-cross libc6-arm64-cross linux-libc-dev-arm64-cross \
  >"$output_dir/toolchain-packages.txt"
cat >"$output_dir/toolchain-packages.expected" <<'EOF'
binutils-aarch64-linux-gnu=2.42-4ubuntu2.12
cpp-13-aarch64-linux-gnu=13.3.0-6ubuntu2~24.04.2cross1
gcc-13-aarch64-linux-gnu=13.3.0-6ubuntu2~24.04.2cross1
gcc-13-aarch64-linux-gnu-base=13.3.0-6ubuntu2~24.04.2cross1
gcc-13-cross-base=13.3.0-6ubuntu2~24.04.2cross1
gcc-14-cross-base=14.2.0-4ubuntu2~24.04.2cross1
gcc-aarch64-linux-gnu=4:13.2.0-7ubuntu1
libc6-arm64-cross=2.39-0ubuntu8cross1
libc6-dev-arm64-cross=2.39-0ubuntu8cross1
libgcc-13-dev-arm64-cross=13.3.0-6ubuntu2~24.04.2cross1
libgcc-s1-arm64-cross=14.2.0-4ubuntu2~24.04.2cross1
linux-libc-dev-arm64-cross=6.8.0-25.25cross1
EOF
diff -u "$output_dir/toolchain-packages.expected" "$output_dir/toolchain-packages.txt"
"$compiler" -nostdlib -c -ffile-prefix-map="$source_dir"=. \
  "$source_dir/static_probe.S" -o "$output_dir/static_probe.o"
"$compiler" -nostdlib -static "$output_dir/static_probe.o" \
  -Wl,--build-id=none -Wl,-e,_start \
  -o "$asset_dir/linux-static"
"$compiler" -O2 -Wall -Wextra -Werror -ffile-prefix-map="$source_dir"=. \
  -DPROBE_OUTPUT='"LINUX_GLIBC_DYNAMIC_OK\n"' "$source_dir/probe.c" \
  -Wl,--build-id=none -o "$asset_dir/linux-glibc-dynamic"
file "$asset_dir/linux-static" "$asset_dir/linux-glibc-dynamic" \
  >"$output_dir/elf-build-info.txt"
(cd "$asset_dir" && sha256sum linux-static linux-glibc-dynamic >SHA256SUMS)
{
  cat "$output_dir/compiler.txt" "$output_dir/toolchain-packages.txt"
  cat "$output_dir/elf-build-info.txt"
} >"$asset_dir/BUILD_INFO.txt"
rm "$output_dir/static_probe.o" "$output_dir/toolchain-packages.expected"
