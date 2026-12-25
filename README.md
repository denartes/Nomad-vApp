# Nomad vApp

Nomad vApp aims to run desktop applications on Android without root or companion
applications, using reusable OS and platform layers.

Nomad vApp packages QEMU-Henge as an Android ARM64 system emulator, provisions
a pinned Alpine ARM64 kernel/initramfs and persistent guest disk, and provides
a local serial console for guest interaction. The VM requests the Henge
accelerator explicitly and runs inside an Android foreground service. The
existing native feasibility probes remain available below the VM controls.

Native compilation and runtime behavior remain unverified. The guest disk is
created persistently but is not yet formatted as a root filesystem; therefore
the implementation must not be treated as a completed persistent guest OS.
No Galaxy S25 guest boot or interactive execution is claimed until physical
testing confirms it.

- [Architecture](docs/ARCHITECTURE.md)
- [Technical investigation and blockers](docs/TECHNICAL-INVESTIGATION.md)
- [Development and CI](docs/DEVELOPMENT.md)
- [Testing and acceptance criteria](docs/TESTING.md)
- [Roadmap](docs/ROADMAP.md)
- [Third-party notices](THIRD_PARTY_NOTICES.md)

Nomad vApp is licensed under [GNU GPL version 2 only](LICENSE). The bundled
Gradle wrapper remains separately licensed under Apache-2.0; see
[third-party notices](THIRD_PARTY_NOTICES.md).
