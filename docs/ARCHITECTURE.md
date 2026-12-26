# Architecture

## Current implementation

The Android activity retains the independent, bounded feasibility probes and
their diagnostics controls. The app also packages an ARM64 QEMU-Henge emulator,
provisions a pinned Alpine kernel/initramfs and persistent raw disk, and offers
a foreground VM service with an interactive serial console and QMP shutdown.

These are experiments, not a runtime abstraction or proof of Galaxy S25
compatibility. Results require running the APK on the target. Child execution
is bounded and its stdout, stderr and exit status are captured. The ptrace
probe uses a forked child and bounded waits. Native calls run in a private
same-UID Android service process, so a native probe crash does not take down
the diagnostic activity. PRoot, Cortex and QEMU user-mode are not execution
backends. The requested VM path uses system emulation and requires the Henge
accelerator without fallback. RWX mappings are not requested. Disabling backup
avoids inadvertently backing up private runtime data.

## Intended boundaries

The current vertical slice uses a common QEMU-Henge system emulator for a
local ARM64 Linux guest:

1. **Execution:** a packaged ARM64 QEMU-Henge executable is started by the
   Android app without KVM. A foreground service owns the QEMU process and QMP
   shutdown socket; the guest serial console provides display output and input.
2. **Provisioning:** the app downloads pinned Alpine kernel, initramfs and
   module-loop assets over HTTPS, resumes partial downloads, validates exact
   sizes and SHA-256, and creates an app-private persistent raw disk. Disk
   creation is atomic; an existing disk with an unexpected size is preserved
   and reported instead of being replaced. A process file lock prevents
   provisioning while QEMU owns the disk.
3. **Linux guest:** the kernel command line identifies `/dev/vdb` as the
   read-only modloop device; `/dev/vda` is the writable guest disk. QEMU user
   networking is enabled without host port forwarding. Guest boot, modloop
   mounting, internet access, and package installation still require physical
   device validation. The writable disk is not yet formatted or mounted by
   the guest, so guest files and packages are not yet persistent.

Not yet implemented:

1. **Graphical presentation:** QEMU-Henge's upstream memfd display stream and
   QMP input must be connected to Android surfaces and touch/keyboard events.
   Current guest interaction is through the serial terminal.
2. **OS images:** independently versioned, shared Linux ARM64 and Windows 11
   ARM64 base images with separate lifecycle and update/rollback policies.
3. **Platform images:** reusable guest agents, runtime libraries/frameworks,
   graphics/input integration and OS-specific configuration.
4. **Application images:** independently installable application metadata,
   dependencies, installation changes and launch configuration.
5. **Writable data:** persistent user files, application preferences and state
   kept separate from immutable base images.
6. **Presentation:** Android activities present individual guest application
   windows and forward input; window discovery/lifecycle, clipboard, launcher
   shortcuts and DeX compatibility require a separate design.

QCOW2 backing files and writable overlays are candidates, not a composable
layer engine. Dependency conflicts, image consistency, shared-backing
concurrency, disk growth, rollback, and independent application instances
require implementation and validation. Windows installation media must be
obtained by the user from legitimate sources; Nomad must not redistribute
Microsoft media or bypass activation.

The proposed image boundary is an immutable OS base, an OS-specific platform
image, optional application images, and a separate writable user-data image.
Changes should be merged into a derived image only after validating package
dependencies and filesystem semantics for that OS; independent application
overlays must not be assumed to compose. The current Alpine netboot initramfs
and blank writable disk do not yet implement those layers, an installed root
filesystem, or a guest management agent. A future agent should use a private
virtio-serial channel with framed structured requests and responses rather
than treating console text as a stable management protocol.

The exact upstream source revisions and build inputs are pinned, but successful
native compilation, APK packaging and target-device execution remain validation
gates. See the [investigation](TECHNICAL-INVESTIGATION.md) and
[third-party notices](../THIRD_PARTY_NOTICES.md). No Galaxy S25 execution claim
is made until physical testing confirms it.
