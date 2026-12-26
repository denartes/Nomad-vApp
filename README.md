# Nomad vApp

Nomad vApp aims to run desktop applications on Android without root or companion
applications, using reusable OS and platform layers.

Nomad vApp packages QEMU-Henge as an Android ARM64 system emulator, provisions
pinned Alpine ARM64 netboot assets and a persistent guest disk, and can install
Alpine's sys root onto that disk with explicit user confirmation. Subsequent
boots use the installed kernel and initramfs; a structured serial command
interface supports APK operations and guest diagnostics. The VM requests the
Henge accelerator explicitly, retains SLIRP's standard guest DNS while using
Android's resolver upstream, and requires healthy Alpine userspace before
enabling installation. It runs inside an Android foreground service.
The existing native feasibility probes remain available below the VM controls.

Build and device execution remain unverified. The installation, package
persistence, networking, modloop mount, and Henge acceleration paths require
physical-device validation; no Galaxy S25 acceptance claim is made.

- [Architecture](docs/ARCHITECTURE.md)
- [Technical investigation and blockers](docs/TECHNICAL-INVESTIGATION.md)
- [Development and CI](docs/DEVELOPMENT.md)
- [Testing and acceptance criteria](docs/TESTING.md)
- [Roadmap](docs/ROADMAP.md)
- [Third-party notices](THIRD_PARTY_NOTICES.md)

Nomad vApp is licensed under [GNU GPL version 2 only](LICENSE). The bundled
Gradle wrapper remains separately licensed under Apache-2.0; see
[third-party notices](THIRD_PARTY_NOTICES.md).
