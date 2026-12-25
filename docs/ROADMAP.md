# Roadmap

1. Verify CI's Cortex archive checksum and provenance checks, build the debug
   APK, and install it on the stock target Galaxy S25.
2. Provision Debian 12 ARM64 and run every existing and Cortex-specific
   diagnostic. The decisive gate is actual static ARM64 and dynamically linked
   glibc execution on Android 15 with target SDK 35; neither compilation nor
   emulator results substitute for this evidence.
3. Investigate any failed execution without silently switching to PRoot, CPU
   emulation, root, ADB, or another disallowed mechanism.
4. After native execution is validated, evaluate licence-compatible embedded
   display/input support and demonstrate one unmodified graphical application.
5. Only after the proof of concept, consider production layer composition,
   application management and launcher integration. Windows, CPU translation,
   audio and GPU acceleration remain future work.
