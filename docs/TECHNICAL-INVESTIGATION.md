# QEMU-Henge implementation status

## Implemented in the repository

- `scripts/build-qemu-henge.sh` pins QEMU-Henge
  `28d4e2906703e241d50eb184437dcea0d062da09`, QEMU
  `005c61c0ef6f6ae615283440b4bb7be51b2c6ddd`, and hashes for its native
  dependencies. It applies the upstream Henge patches and a minimal Android
  Meson adjustment that skips `librt` detection on Bionic, which provides the
  relevant APIs through libc; QEMU's upstream Bionic path uses `memfd_create`
  when POSIX `shm_open` is unavailable. It builds an Android ARM64
  `aarch64-softmmu` executable with `--enable-henge`; no Qodroid app, KVM,
  root, companion process, or QEMU user-mode backend is used.
- The Gradle pre-build task places the executable in `jniLibs/arm64-v8a`, so
  Android extracts it with the APK-managed native libraries instead of
  executing a downloaded binary from writable app storage. CI uploads the APK
  and a corresponding-source archive containing upstream source, patches,
  dependencies, notices, and the build script.
- `VmProvisioner` downloads the pinned Alpine 3.22.8 ARM64 netboot kernel and
  initramfs over HTTPS. It resumes valid range downloads, checks exact byte
  counts and SHA-256, and creates an app-private 2 GiB raw
  disk. A legacy 512 MiB disk can grow in place without changing existing
  bytes; unexpected disk sizes are preserved and reported.
- `LocalVmService` starts a foreground QEMU-Henge process with `-accel henge`,
  1 vCPU, 1 GiB RAM, virtio storage/network, a serial console, and a QMP
  shutdown socket. The UI exposes provisioning status, console output/input,
  start, and controlled shutdown. If the guest does not shut down, QEMU is
  terminated and then forcibly reaped.

The user reports that the previous APK launched QEMU-Henge and exited with
code 0 on a stock Galaxy S25 running Android 15. Guest readiness, interactive
commands and restart with the changes described here are not yet verified.

## Linux guest and storage

Alpine netboot assets are currently the first Linux guest target. The VM boots
the normal Alpine netboot initramfs on `ttyAMA0`. At a login prompt the user
can enter credentials through the serial console. A random shell-response
challenge, not a login banner or running process, is required for ready status.
QEMU is configured with user-mode SLIRP networking and a writable virtio raw
disk. Guest readiness and command execution have not yet been confirmed.
The raw disk is formatted and partitioned only after the user confirms the
installer action. Existing data is otherwise preserved. Application
installation and package/user-data persistence across restart remain physical
device acceptance checks.

The guest kernel is an Alpine AArch64 EFI zboot image. The pinned QEMU ARM64
direct loader contains zboot decompression support. Alpine's OpenRC modloop
service resolves a URL or regular file and loop-mounts the module image; a raw
block device such as `/dev/vdb` is not a valid modloop file. The netboot
command line now supplies the release HTTPS modloop URL instead. This fixes
the source-level path mismatch, but successful network retrieval and mounting
remain unverified until the device serial log confirms them.

The app now offers an explicit persistent installation action. It configures
the signed Alpine 3.22 main/community repositories and DHCP, invokes
`setup-disk -m sys -k virt -s 0 /dev/vda` with `BOOTLOADER=none`, and requires
an explicit destructive confirmation in the Android UI. On success it locates
the installed root/boot filesystems, exports the installed matching kernel
and initramfs to app-private files, and restarts with the installed ext4 root
UUID. The stock netboot pair is not reused for the installed root because its
initramfs does not contain the ext4 module. This install, kernel handoff, and
subsequent package persistence are build-implemented but have not been run on
a physical device.

Qodroid revision `4418b631946ebb11e3e6df3f8fb8f025d6abbee1` uses the
same Henge revision with `virt,gic-version=3,its=off,virtualization=off` and
defaults to `cortex-a53`. Nomad uses those settings and temporarily uses one
vCPU to isolate SMP; Qodroid's kernel, initrd and root filesystem are different.
Qodroid passes an explicit UTC RTC with a configurable host/VM clock; Nomad
currently uses QEMU's RTC and ARM timer defaults. Qodroid's own Alpine
command line includes Podroid-specific settings and disables mitigations;
Nomad uses the stock netboot DHCP and virtio-module parameters instead and
does not disable those mitigations. The effect of these differences on this
guest has not been tested. This alignment does not establish that Alpine boots.
The upstream ICC histogram
in `accel/henge/henge-cpu.c` printed continuously without a trace guard. The
local patch gates only that histogram on Henge's `sysreg` trace category,
leaving errors and other diagnostics intact.

QCOW2 backing chains and writable overlays have not been demonstrated. They
can provide copy-on-write images, but do not by themselves implement arbitrary
composable OS/platform/application layers. Still required are tests for
immutable base images, derived platform and application images, separate
persistent user data, backing-image reuse, independent instances, dependency
conflicts, disk growth, consistency, concurrent access, updates, and rollback
without changing the base.

## Display, input, OS support

The initial output and input surface is the guest serial console rendered in an
Android activity. This is not graphical display integration. There is no
guest-window discovery, framebuffer presentation, pointer/touch mapping,
clipboard, Android launcher shortcut, or DeX integration yet. The intended
next display step is to use QEMU-Henge's Android display path or a local
authenticated display transport with Android-owned surfaces; window lifecycle
and input mapping need to be designed and tested before advertising individual
application windows.

No Windows image, firmware, guest drivers, or provisioning path is included.
Windows 11 ARM64 compatibility remains untested. Any later installation media
must be obtained by the user; Nomad must neither distribute Microsoft media nor
bypass activation.

## Platform validation and known gaps

The project targets Android API 35 and packages the executable as an ARM64
native library. The execution service requires `-accel henge`; it deliberately
does not fall back to TCG, Cortex, PRoot, or QEMU user-mode. If Henge cannot
initialize on a device without KVM, startup should fail visibly rather than
claiming a running VM. The reported device launch did not establish guest
readiness or validate the current changes.

Still required before claiming the Linux VM proof of concept:

1. Successful reproducible native compilation and APK packaging in CI.
2. A valid kernel/firmware boot path, persistent guest root/data use, and
   verified guest communication.
3. Device evidence for actual Henge accelerator initialization, guest boot,
   console input/output, network access, guest CPU/memory configuration,
   shutdown, disk persistence, and subsequent restart.
4. Build/runtime version, boot-stage, guest identity, resource-use, disk-chain,
   QMP communication, process cleanup, and execution-log diagnostics.
5. Functional guest graphical output/input and separate feature feasibility
   for Windows ARM64.

Do not treat packaged version strings, a successful `--version`, artifact
existence, or CI compilation as evidence that Henge acceleration or a guest
works on an Android device.

## Licensing and source distribution

Nomad vApp project code is GPL-2.0-only. QEMU-Henge and the pinned QEMU are
GPL-2.0; the pinned dependency inventory includes libslirp (BSD-3-Clause),
GLib (LGPL-2.1-or-later), PCRE2 (BSD-3-Clause), libffi (MIT), and Pixman (MIT).
Their source archives preserve upstream license texts and notices. The
workflow's corresponding-source artifact is intended to accompany the APK;
distribution must retain the APK's exact source archive, build scripts, and
dependency notices. Gradle wrapper files retain their separate Apache-2.0
notices. See [`THIRD_PARTY_NOTICES.md`](../THIRD_PARTY_NOTICES.md).
