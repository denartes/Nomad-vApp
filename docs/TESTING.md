# Testing

## Automated

CI is configured to run Android lint, unit-test tasks and `assembleDebug` from
a clean checkout, then upload the APK and diagnostics. There are currently no
unit or instrumentation tests, and no successful CI run is claimed. An APK
build alone does not validate Linux execution. In the investigation environment,
XML parsing and wrapper startup were checked, but Google Maven resolution
blocked the Android build.

## Physical-device acceptance

All of the following remain **not tested**, including installation:

1. Install the debug APK on a stock, locked Galaxy S25 SM-S931B, Android 15,
   One UI 7, without root or companion applications. Check status and disabled
   buttons and expand/collapse diagnostics.
2. After an execution backend exists, provision its verified ARM64 rootfs from
   the UI; restart the Android app and confirm it persists. From the backend,
   not Android's shell, capture output and exit codes for `uname -m`,
   `cat /etc/os-release` and `echo "Hello from Nomad vApp"`. Verify error and
   stop paths and that no terminal configuration is needed.
3. After graphics exist, launch Mousepad in the dedicated activity, test touch,
   physical mouse and keyboard and, where supported, the software keyboard.
   Stop and relaunch it; repeat after activity recreation and app restart.
4. Record device build, APK revision, results and diagnostics. Check process
   cleanup and verify no root, ADB, external display client or unauthenticated
   network listener is required during normal operation.

Execution feasibility gates and failure evidence are described in the
[investigation](TECHNICAL-INVESTIGATION.md). None of these acceptance criteria
can be inferred from the current status screen.
