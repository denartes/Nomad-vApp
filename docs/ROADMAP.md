# Roadmap

1. Build and validate the packaged QEMU-Henge backend and Alpine guest on the
   specified stock Galaxy S25/Android 15 device; record actual boot, console,
   network, input, disk persistence, shutdown and restart results.
2. Connect QEMU-Henge's memfd display stream and QMP input to an Android
   Surface; the initial frontend is the interactive serial console.
3. Evaluate QCOW2 base/backing images, derived platform/application images and
   writable overlays. Validate sharing, concurrent access, dependency
   conflicts, consistency, disk growth and rollback rather than treating a
   backing chain as arbitrary composable layers.
4. Investigate Windows 11 ARM64 UEFI, drivers, provisioning, communication and
   application launch using user-obtained installation media; do not
   redistribute Microsoft media or bypass activation.
5. Design Android presentation for individual guest windows, input, clipboard,
   launcher shortcuts and DeX. Full graphical integration follows the Linux VM
   proof of concept.
