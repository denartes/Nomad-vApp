# Roadmap

1. Verify the clean GitHub Actions build, install its APK on the target device,
   and share the full probe diagnostics.
2. Use those device results to decide whether direct Linux execution, an
   alternative loader, or a different architecture is technically and legally
   viable. Do not infer PRoot viability from a child `ptrace` pass alone.
3. If a compliant path is demonstrated, implement authenticated, recoverable
   rootfs provisioning and a real ARM64 runtime with observable process
   lifecycle. Test actual Linux commands from the runtime.
4. Evaluate licence-compatible embedded X11 integration and demonstrate one
   unmodified graphical application with input and lifecycle handling.
5. Only after the PoC, consider reusable layers, app management and launcher
   integration. Windows, CPU translation, audio and GPU acceleration remain
   future work.
