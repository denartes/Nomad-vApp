# Roadmap

1. Verify the clean GitHub Actions build and install the UI foundation on the
   target device.
2. Resolve and document the API 35 executable-packaging and PRoot/`ptrace`
   feasibility gates. If no compliant path is found, stop and evaluate alternatives.
3. Implement authenticated, recoverable rootfs provisioning and a real ARM64
   runtime with observable process lifecycle. Test actual Linux commands.
4. Evaluate licence-compatible embedded X11 integration and demonstrate one
   unmodified graphical application with input and lifecycle handling.
5. Only after the PoC, consider reusable layers, app management and launcher
   integration. Windows, CPU translation, audio and GPU acceleration remain
   future work.
