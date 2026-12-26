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
2. **Provisioning:** the app downloads pinned Alpine kernel and initramfs
   assets over HTTPS, resumes partial downloads, validates exact sizes and
   SHA-256, and creates an app-private 2 GiB persistent raw disk. Alpine's
   signed modloop is retrieved through its release HTTPS URL during netboot.
   A legacy 512 MiB disk is expanded in place without changing existing bytes;
   disks of other unexpected sizes are preserved. A process file lock prevents
   provisioning while QEMU owns the disk.
3. **Linux guest:** initial netboot uses Alpine's HTTPS modloop URL and signed
   `v3.22/main` repository. After explicit user confirmation that the guest
   disk will be erased, the app invokes Alpine's `setup-disk` in `sys` mode,
   with swap disabled and no bootloader. It exports the installed matching
   kernel/initramfs to app-private files and reboots with the installed root
   UUID, ext4, and virtio modules. Subsequent APK package, configuration, and
   user-data writes go to the guest's persistent root filesystem.
4. **Management and networking:** a bounded serial request/response protocol
   returns separate stdout, stderr, and exit status. The UI exposes shell
   commands, APK operations, and DHCP/DNS/HTTPS/package diagnostics. QEMU
   user-mode networking provides guest DHCP/NAT and no host port forwarding by
   default. Android default-network and DNS changes are monitored; SLIRP's DNS
   resolver is selected at VM launch, so a resolver change currently requires
   a guest restart. These paths require physical-device validation.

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
and sys-installed guest do not implement independently managed application
layers. The initial structured command protocol is carried over the serial
console and bounded by response size and time; it is a transitional interface,
not an installed guest daemon. A future agent should use a private
virtio-serial channel with framed structured requests and responses rather
than treating console text as a stable management protocol.

The exact upstream source revisions and build inputs are pinned, but successful
native compilation, APK packaging and target-device execution remain validation
gates. See the [investigation](TECHNICAL-INVESTIGATION.md) and
[third-party notices](../THIRD_PARTY_NOTICES.md). No Galaxy S25 execution claim
is made until physical testing confirms it.
