#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-2.0-only
# Copyright (C) 2026 denartes
set -euo pipefail

OUTPUT_DIR=${1:?usage: build-qemu-henge.sh OUTPUT_DIR}
REPO_ROOT=$(git -C "$(dirname "${BASH_SOURCE[0]}")/.." rev-parse --show-toplevel)
NDK=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
if [[ -z "$NDK" || ! -d "$NDK/toolchains/llvm/prebuilt" ]]; then
  echo "Set ANDROID_NDK_HOME to the Android NDK 27.3.13750724 directory." >&2
  exit 2
fi
for tool in curl sha256sum tar patch make pkg-config meson ninja autoreconf; do
  command -v "$tool" >/dev/null || {
    echo "Missing native build tool: $tool" >&2
    exit 2
  }
done

HOST_TAG=${ANDROID_NDK_HOST_TAG:-linux-x86_64}
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG"
API=35
WORK=${QEMU_HENGE_WORK_DIR:-"${TMPDIR:-/tmp}/nomad-vapp-qemu-henge"}
SOURCES="$WORK/sources"
PREFIX="$WORK/prefix"
WRAPPERS="$WORK/wrappers"
BUILD="$WORK/build"
QEMU_BUILD="$WORK/qemu-build"
mkdir -p "$SOURCES" "$PREFIX" "$WRAPPERS" "$BUILD" "$QEMU_BUILD" \
  "$OUTPUT_DIR/jniLibs/arm64-v8a"

fetch() {
  local name=$1 url=$2 expected=$3 archive="$WORK/$1.archive"
  if [[ ! -f "$archive" ]] || [[ "$(sha256sum "$archive" | cut -d' ' -f1)" != "$expected" ]]; then
    rm -f "$archive"
    curl --silent --show-error --fail --location --retry 3 --retry-all-errors \
      --output "$archive.part" "$url"
    echo "$expected  $archive.part" | sha256sum --check --status || {
      rm -f "$archive.part"
      echo "SHA-256 verification failed for $name." >&2
      exit 1
    }
    mv "$archive.part" "$archive"
  fi
  printf '%s\n' "$archive"
}

extract() {
  local name=$1 url=$2 hash=$3 archive directory
  archive=$(fetch "$name" "$url" "$hash")
  directory="$SOURCES/$name"
  rm -rf "$directory"
  mkdir -p "$directory"
  tar -xf "$archive" --strip-components=1 -C "$directory"
}

extract qemu \
  https://codeload.github.com/qemu/qemu/tar.gz/005c61c0ef6f6ae615283440b4bb7be51b2c6ddd \
  59a76cf1f21ccb66564e3562ec702c3d1827dc028465e47bafb4b3573e8473a4
extract qemu-henge \
  https://codeload.github.com/mf9593/qemu-henge/tar.gz/28d4e2906703e241d50eb184437dcea0d062da09 \
  c54d947b992d93c514bfd5858e8d08c819ff94ddfba99eda94a037c595952255
extract pcre2 \
  https://github.com/PCRE2Project/pcre2/releases/download/pcre2-10.44/pcre2-10.44.tar.gz \
  86b9cb0aa3bcb7994faa88018292bc704cdbb708e785f7c74352ff6ea7d3175b
extract libffi \
  https://github.com/libffi/libffi/releases/download/v3.4.6/libffi-3.4.6.tar.gz \
  b0dea9df23c863a7a50e825440f3ebffabd65df1497108e5d437747843895a4e
extract glib \
  https://codeload.github.com/GNOME/glib/tar.gz/refs/tags/2.82.5 \
  88a95bf56d1e0dec9480081995ebe238e0e51cc6fff687c8724f36fe04d6627f
extract gvdb \
  https://codeload.github.com/GNOME/gvdb/tar.gz/0854af0fdb6d527a8d1999835ac2c5059976c210 \
  08352e54e8216d9001820c627c62858585465b51dc557cc22f0f4770ed182ebd
extract proxy-libintl \
  https://codeload.github.com/frida/proxy-libintl/tar.gz/refs/tags/0.4 \
  13ef3eea0a3bc0df55293be368dfbcff5a8dd5f4759280f28e030d1494a5dffb
extract pixman \
  https://archive.ubuntu.com/ubuntu/pool/main/p/pixman/pixman_0.46.4.orig.tar.gz \
  d09c44ebc3bd5bee7021c79f922fe8fb2fb57f7320f55e97ff9914d2346a591c
extract libslirp \
  https://codeload.github.com/utmapp/libslirp/tar.gz/26be815b86e8d49add8c9a8b320239b9594ff03d \
  abd190c8213f259ab9fc1a411b8dd87c54b7aeba329d3f87f4f4aa82d921bbc9
extract dtc \
  https://codeload.github.com/qemu/dtc/tar.gz/b6910bec11614980a21e46fbccc35934b671bd81 \
  e115f987eec23a1ba25150a46ced1675de3716072d3b4905afb3a9cda0f007c7
extract keycodemapdb \
  https://codeload.github.com/qemu/keycodemapdb/tar.gz/f5772a62ec52591ff6870b7e8ef32482371f22c6 \
  d014b53382dbb17b8196ad12f50de7f20d0ef1b9f7d54b0be51a6cbb14209195
extract berkeley-softfloat-3 \
  https://codeload.github.com/qemu/berkeley-softfloat-3/tar.gz/b64af41c3276f97f0e181920400ee056b9c88037 \
  faae889814ea6a292f7ca03d9b36e6c7e95bab2a64777804883cc822b8d48757
extract berkeley-testfloat-3 \
  https://codeload.github.com/qemu/berkeley-testfloat-3/tar.gz/e7af9751d9f9fd3b47911f51a5cfd08af256a9ab \
  e7a09d51dc7e96cb8422c919c85fc3833d4f788567638c9162ef5cd7db59b1df
mkdir -p "$SOURCES/glib/subprojects/gvdb"
cp -a "$SOURCES/gvdb/." "$SOURCES/glib/subprojects/gvdb/"
mkdir -p "$SOURCES/glib/subprojects/proxy-libintl"
cp -a "$SOURCES/proxy-libintl/." "$SOURCES/glib/subprojects/proxy-libintl/"
mkdir -p "$SOURCES/qemu/subprojects/dtc"
cp -a "$SOURCES/dtc/." "$SOURCES/qemu/subprojects/dtc/"
mkdir -p "$SOURCES/qemu/subprojects/keycodemapdb"
cp -a "$SOURCES/keycodemapdb/." "$SOURCES/qemu/subprojects/keycodemapdb/"
for dependency in berkeley-softfloat-3 berkeley-testfloat-3; do
  mkdir -p "$SOURCES/qemu/subprojects/$dependency"
  cp -a "$SOURCES/$dependency/." "$SOURCES/qemu/subprojects/$dependency/"
  cp -a "$SOURCES/qemu/subprojects/packagefiles/$dependency/." \
    "$SOURCES/qemu/subprojects/$dependency/"
done

TRIPLE=aarch64-linux-android
CC="$TOOLCHAIN/bin/${TRIPLE}${API}-clang"
CXX="$TOOLCHAIN/bin/${TRIPLE}${API}-clang++"
AR="$TOOLCHAIN/bin/llvm-ar"
RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
STRIP="$TOOLCHAIN/bin/llvm-strip"
export CC CXX AR RANLIB STRIP
export CFLAGS="-O2 -fPIC"
export CXXFLAGS="-O2 -fPIC"
export LDFLAGS="-Wl,-z,max-page-size=16384"
export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig"
export PKG_CONFIG_PATH=

for tool in gcc g++ ar ranlib strip nm pkg-config; do
  case "$tool" in
    gcc) target="$CC" ;;
    g++) target="$CXX" ;;
    ar) target="$AR" ;;
    ranlib) target="$RANLIB" ;;
    strip) target="$STRIP" ;;
    nm) target="$TOOLCHAIN/bin/llvm-nm" ;;
    pkg-config) target="$(command -v pkg-config)" ;;
  esac
  printf '#!/usr/bin/env bash\nexec "%s" "$@"\n' "$target" \
    > "$WRAPPERS/${TRIPLE}-$tool"
  chmod +x "$WRAPPERS/${TRIPLE}-$tool"
done
export PATH="$WRAPPERS:$PATH"

build_autotools() {
  local name=$1
  shift
  (
    cd "$SOURCES/$name"
    if [[ -x ./configure ]]; then
      :
    elif [[ -x ./autogen.sh ]]; then
      NOCONFIGURE=1 ./autogen.sh
    else
      autoreconf -fi
    fi
    ./configure --host="$TRIPLE" --prefix="$PREFIX" \
      --disable-shared --enable-static "$@"
    make -j"$(nproc)"
    make install
  )
}

build_autotools pcre2 \
  --enable-pcre2-8 --disable-pcre2-16 --disable-pcre2-32 \
  --disable-pcre2grep-libz --disable-pcre2grep-libbz2 \
  --disable-pcre2test-libreadline --disable-jit
build_autotools libffi --disable-docs --disable-multi-os-directory

cat > "$WORK/android-aarch64.ini" <<EOF
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$AR'
strip = '$STRIP'
pkg-config = 'pkg-config'

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'

[properties]
needs_exe_wrapper = true
EOF

if [[ ! -f "$PREFIX/lib/pkgconfig/glib-2.0.pc" ]]; then
  meson setup "$BUILD/glib" "$SOURCES/glib" \
    --cross-file "$WORK/android-aarch64.ini" \
    --prefix "$PREFIX" --default-library static --wrap-mode nodownload \
    -Dtests=false -Dintrospection=disabled -Dnls=disabled \
    -Dselinux=disabled -Dlibmount=disabled -Dsysprof=disabled -Dlibelf=disabled
  ninja -C "$BUILD/glib" -j"$(nproc)"
  ninja -C "$BUILD/glib" install
fi

if [[ ! -f "$PREFIX/lib/pkgconfig/pixman-1.pc" ]]; then
  meson setup "$BUILD/pixman" "$SOURCES/pixman" \
    --cross-file "$WORK/android-aarch64.ini" \
    --prefix "$PREFIX" --default-library static --wrap-mode nodownload \
    -Dtests=disabled -Dlibpng=disabled
  ninja -C "$BUILD/pixman" -j"$(nproc)"
  ninja -C "$BUILD/pixman" install
fi

patch -d "$SOURCES/libslirp" -p1 --batch \
  < "$SOURCES/qemu-henge/patches/0004-libslirp-dns-env.patch"
if [[ ! -f "$PREFIX/lib/pkgconfig/slirp.pc" ]]; then
  meson setup "$BUILD/libslirp" "$SOURCES/libslirp" \
    --cross-file "$WORK/android-aarch64.ini" \
    --prefix "$PREFIX" --default-library static --wrap-mode nodownload
  ninja -C "$BUILD/libslirp" -j"$(nproc)"
  ninja -C "$BUILD/libslirp" install
fi

for patch_file in 0001-henge-engine.patch 0002-henge-accel.patch \
  0003-henge-upstream-hooks.patch 0005-qodroid-platform.patch; do
  patch -d "$SOURCES/qemu" -p1 --batch \
    < "$SOURCES/qemu-henge/patches/$patch_file"
done
patch -d "$SOURCES/qemu" -p1 --batch \
  < "$REPO_ROOT/native/patches/0001-qemu-bionic-no-rt.patch"
patch -d "$SOURCES/qemu" -p1 --batch \
  < "$REPO_ROOT/native/patches/0002-henge-icc-trace.patch"

(
  rm -rf "$QEMU_BUILD"
  mkdir -p "$QEMU_BUILD"
  cd "$QEMU_BUILD"
  export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig"
  "$SOURCES/qemu/configure" \
    --target-list=aarch64-softmmu \
    --cross-prefix="$WRAPPERS/${TRIPLE}-" \
    --cc="$CC" --cxx="$CXX" \
    --with-pkgversion="qemu-henge-28d4e29-qemu-005c61c" \
    --enable-henge --enable-slirp \
    --enable-vnc --enable-pixman \
    --enable-fdt=internal \
    --disable-virtfs --disable-attr --disable-tpm --disable-xen \
    --disable-gtk --disable-sdl --disable-libudev \
    --disable-werror --disable-zstd \
    --disable-alsa --disable-pa --disable-docs \
    --disable-guest-agent --disable-modules --disable-capstone \
    --disable-malloc-trim --disable-keyring --disable-l2tpv3 \
    --disable-plugins --disable-replication \
    --disable-vhost-crypto --disable-vhost-kernel \
    --disable-vhost-vdpa --disable-vhost-user \
    -Ddefault_library=static
  make -j"$(nproc)" qemu-system-aarch64
)

NATIVE_BINARY="$QEMU_BUILD/qemu-system-aarch64"
run_checked() {
  local step=$1
  shift
  printf 'QEMU-Henge: %s\n' "$step" >&2
  if "$@"; then
    return 0
  else
    local status=$?
    printf 'QEMU-Henge: %s failed (exit %d):' "$step" "$status" >&2
    printf ' %q' "$@" >&2
    printf '\n' >&2
    return "$status"
  fi
}

validate_elf() {
  local binary=$1 label=$2
  local header_report="$WORK/$label-elf-header.txt"
  local program_report="$WORK/$label-elf-program-headers.txt"
  local dynamic_report="$WORK/$label-elf-dynamic.txt"
  local load_segment alignment offset virtual_address offset_value virtual_value
  local alignment_value load_count=0
  local -a fields

  run_checked "inspect $label ELF header" \
    "$TOOLCHAIN/bin/llvm-readelf" -h "$binary" > "$header_report"
  grep -E '^[[:space:]]*Class:[[:space:]]+ELF64$' "$header_report" >/dev/null || {
    echo "QEMU-Henge: $label executable is not ELF64." >&2
    return 1
  }
  grep -E '^[[:space:]]*Type:[[:space:]]+DYN' "$header_report" >/dev/null || {
    echo "QEMU-Henge: $label executable is not position-independent (ET_DYN)." >&2
    return 1
  }
  grep -E '^[[:space:]]*Machine:[[:space:]]+AArch64$' "$header_report" >/dev/null || {
    echo "QEMU-Henge: $label executable is not Android ARM64/AArch64." >&2
    return 1
  }

  run_checked "inspect $label ELF program headers" \
    "$TOOLCHAIN/bin/llvm-readelf" -lW "$binary" > "$program_report"
  grep -E 'Requesting program interpreter: /system/bin/linker64' \
    "$program_report" >/dev/null || {
    echo "QEMU-Henge: $label ELF interpreter is not Android's /system/bin/linker64." >&2
    return 1
  }
  while IFS= read -r load_segment; do
    read -r -a fields <<< "$load_segment"
    offset=${fields[1]}
    virtual_address=${fields[2]}
    alignment=${fields[${#fields[@]}-1]}
    if [[ ! "$offset" =~ ^0x[[:xdigit:]]+$ ||
      ! "$virtual_address" =~ ^0x[[:xdigit:]]+$ ||
      ! "$alignment" =~ ^0x[[:xdigit:]]+$ ]]; then
      echo "QEMU-Henge: unable to parse $label ELF LOAD segment: $load_segment" >&2
      return 1
    fi
    offset_value=$((16#${offset#0x}))
    virtual_value=$((16#${virtual_address#0x}))
    alignment_value=$((16#${alignment#0x}))
    if (( alignment_value < 16384 ||
      offset_value % 16384 != virtual_value % 16384 )); then
      echo "QEMU-Henge: $label ELF LOAD segment violates 16-KiB page alignment: $load_segment" >&2
      return 1
    fi
    ((load_count += 1))
  done < <(awk '$1 == "LOAD" { print }' "$program_report")
  (( load_count > 0 )) || {
    echo "QEMU-Henge: $label ELF has no loadable segments." >&2
    return 1
  }

  run_checked "inspect $label ELF shared-library dependencies" \
    "$TOOLCHAIN/bin/llvm-readelf" -dW "$binary" > "$dynamic_report"
  grep -E 'Shared library: \[' "$dynamic_report" >/dev/null || {
    echo "QEMU-Henge: $label ELF has no declared Android runtime dependencies." >&2
    return 1
  }
  awk '
    /Shared library:/ {
      library = $0
      sub(/^.*Shared library: \[/, "", library)
      sub(/\].*$/, "", library)
      if (library !~ /^(libz|libm|libaaudio|libdl|libc|liblog|libandroid)\.so$/) {
        print "QEMU-Henge: unexpected non-platform shared dependency: " library > "/dev/stderr"
        invalid = 1
      }
    }
    END { exit invalid }
  ' "$dynamic_report" || {
    echo "QEMU-Henge: $label includes a non-platform shared library instead of static APK-linked dependencies." >&2
    return 1
  }
  grep -E 'Shared library: \[' "$dynamic_report"
}

validate_elf "$NATIVE_BINARY" native

PACKAGED_BINARY="$OUTPUT_DIR/jniLibs/arm64-v8a/libqemu-system-aarch64.so"
run_checked "stage QEMU-Henge executable in Android ARM64 jniLibs" \
  cp "$NATIVE_BINARY" "$PACKAGED_BINARY"
run_checked "set packaged executable permissions" chmod 0755 "$PACKAGED_BINARY"
run_checked "strip packaged QEMU-Henge executable" \
  "$TOOLCHAIN/bin/llvm-strip" "$PACKAGED_BINARY"
validate_elf "$PACKAGED_BINARY" packaged

SOURCE_ARCHIVE="$OUTPUT_DIR/qemu-henge-corresponding-source.tar.gz"
run_checked "clear corresponding-source staging directory" rm -rf "$WORK/project-source"
run_checked "create corresponding-source staging directory" \
  mkdir -p "$WORK/project-source"
SOURCE_FILE_LIST="$WORK/project-source-files.nul"
run_checked "list corresponding source files" \
  git -C "$REPO_ROOT" ls-files --cached --others --exclude-standard -z \
  > "$SOURCE_FILE_LIST"
while IFS= read -r -d '' source_file; do
  source_path="$REPO_ROOT/$source_file"
  if [[ -e "$source_path" || -L "$source_path" ]]; then
    run_checked "create source staging path for $source_file" \
      mkdir -p "$WORK/project-source/$(dirname "$source_file")"
    run_checked "stage corresponding source file $source_file" \
      cp -a "$source_path" "$WORK/project-source/$source_file"
  fi
done < "$SOURCE_FILE_LIST"
run_checked "create GPL corresponding-source archive" tar -czf "$SOURCE_ARCHIVE" \
  -C "$SOURCES" qemu qemu-henge pcre2 libffi glib gvdb proxy-libintl pixman libslirp dtc keycodemapdb berkeley-softfloat-3 berkeley-testfloat-3 \
  -C "$WORK/project-source" .
run_checked "write packaged binary and source archive checksums" \
  sha256sum "$PACKAGED_BINARY" "$SOURCE_ARCHIVE" > "$OUTPUT_DIR/SHA256SUMS"
echo "QEMU-Henge ARM64 executable: $OUTPUT_DIR/jniLibs/arm64-v8a/libqemu-system-aarch64.so"
echo "Corresponding source archive: $SOURCE_ARCHIVE"
