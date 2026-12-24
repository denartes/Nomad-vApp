# Architecture

## Current implementation

The Android activity presents status, disabled runtime controls and expandable
diagnostics. There is no runtime, downloaded asset, native component, display
server, application manager or layer implementation. There are no network or
storage permissions. Disabling backup avoids inadvertently backing up future
private runtime data without an explicit design.

## Intended boundaries

These are responsibilities, not implemented interfaces:

1. **Presentation:** an Android activity hosts application pixels and forwards
   input; diagnostic UI stays separate from the eventual user experience.
2. **Application management:** metadata, configuration, install/remove and
   lifecycle; it calls a runtime contract rather than a concrete backend.
3. **Runtime:** provision, execute, observe and stop processes. A native ARM64
   Linux backend is the first candidate; Windows and CPU translation are out of
   scope. A contract should be introduced when a real backend proves its needs.
4. **OS layer:** a reusable ARM64 Linux root filesystem. Debian is a candidate,
   not an adopted distribution.
5. **Platform layer:** shared display, input and application libraries, with
   future audio, networking and filesystem integration.
6. **Application layer:** app binaries and metadata, with independent persistent
   data. A real layer engine and launcher integration are future work.

The intended backend runs in the Android application sandbox and uses the host
kernel; PRoot is not a VM or an isolation boundary. The primary blocker is
executing unmodified dynamically linked Linux programs under target API 35
without violating platform restrictions. See the [investigation](TECHNICAL-INVESTIGATION.md)
before implementing a runtime or committing to a display protocol.
