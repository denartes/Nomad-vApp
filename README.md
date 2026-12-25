# Nomad vApp

Nomad vApp aims to run desktop applications on Android without root or companion
applications, using reusable OS and platform layers.

**Status: Cortex v1.30.12 integration candidate.** The Android app includes
the ARM64 standalone runtime, on-demand verified Debian 12 rootfs provisioning,
and independent runtime/execution diagnostics alongside the existing probes.
Target SDK remains 35. No successful Galaxy S25 execution or build is claimed;
the static and glibc execution gates require testing the debug APK on-device.

- [Architecture](docs/ARCHITECTURE.md)
- [Technical investigation and blockers](docs/TECHNICAL-INVESTIGATION.md)
- [Development and CI](docs/DEVELOPMENT.md)
- [Testing and acceptance criteria](docs/TESTING.md)
- [Roadmap](docs/ROADMAP.md)
- [Third-party notices](THIRD_PARTY_NOTICES.md)

The project is licensed under [Apache 2.0](LICENSE).
