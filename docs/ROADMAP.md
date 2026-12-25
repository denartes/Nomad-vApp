# Roadmap

1. Verify the clean Android CI build and run the diagnostic APK on the specified
   stock Galaxy S25/Android 15 device. Record actual results; do not infer
   support from source inspection or CI.
2. Resolve QEMU-Henge provenance and build reproducibility: pin upstream source,
   apply the exact Qodroid-referenced revision/build configuration, build
   Android ARM64 reproducibly, and verify backend/version diagnostics.
3. Complete a distribution-level license review before incorporating or
   shipping QEMU-Henge. Preserve Apache-2.0 for compatible Nomad code and
   satisfy all obligations for any selected third-party components.
4. On the target without KVM, boot a minimal ARM64 Linux guest, run a
   host-to-guest command, report resources, and prove persistent disk
   create/restart/controlled shutdown behavior.
5. Evaluate QCOW2 base/backing images, derived platform/application images and
   writable overlays. Validate sharing, concurrent access, dependency
   conflicts, consistency, disk growth and rollback rather than treating a
   backing chain as arbitrary composable layers.
6. Investigate Windows 11 ARM64 UEFI, drivers, provisioning, communication and
   application launch using user-obtained installation media; do not
   redistribute Microsoft media or bypass activation.
7. Design Android presentation for individual guest windows, input, clipboard,
   launcher shortcuts and DeX. Full graphical integration follows the Linux VM
   proof of concept.

Native Linux userspace/PRoot and Cortex work are preserved as existing
investigation, but are not the primary architecture and should not receive
further feature development while the unified VM path is evaluated. The current
APK remains a diagnostic probe; VM provisioning, lifecycle, images and layers
are not yet implemented.
