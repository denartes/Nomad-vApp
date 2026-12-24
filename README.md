# Nomad vApp

Nomad vApp aims to run desktop applications on Android without root or companion
applications, using reusable OS and platform layers.

**Status: executable feasibility probes.** The APK now contains ARM64 JNI and
native ELF probes for API 35 execution, filesystem restrictions, executable
mappings, and child `ptrace`, with per-test diagnostics and copy/share controls.
The probes do not implement a Linux runtime. No Galaxy S25 results or successful
APK build are claimed; run the installed APK's tests and share the diagnostics
before drawing device-specific conclusions.

- [Architecture](docs/ARCHITECTURE.md)
- [Technical investigation and blockers](docs/TECHNICAL-INVESTIGATION.md)
- [Development and CI](docs/DEVELOPMENT.md)
- [Testing and acceptance criteria](docs/TESTING.md)
- [Roadmap](docs/ROADMAP.md)
- [Third-party notices](THIRD_PARTY_NOTICES.md)

The project is licensed under [Apache 2.0](LICENSE).
