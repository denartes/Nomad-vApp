#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-2.0-only
# Copyright (C) 2026 denartes

set -euo pipefail

script="$(cd "$(dirname "$0")" && pwd)/gradle-ci.sh"
temp="$(mktemp -d)"
trap 'rm -rf "$temp"' EXIT
mkdir -p "$temp/bin"

cat > "$temp/gradlew" <<'EOF'
#!/usr/bin/env bash
set -eu
attempt=0
[[ ! -f attempts ]] || read -r attempt < attempts
attempt=$((attempt + 1))
echo "$attempt" > attempts
printf '%s\n' "$*" >> arguments
case "$SCENARIO" in
  eventual)
    if ((attempt <= 2)); then echo 'HTTP 429 Too Many Requests'; exit 23; fi
    echo 'Gradle success'
    ;;
  exhausted)
    echo 'HTTP 429 Too Many Requests'
    exit "$((20 + attempt))"
    ;;
  compile)
    echo 'Kotlin compilation failed'
    exit 17
    ;;
  success) echo 'Gradle success' ;;
  *) exit 99 ;;
esac
EOF
cat > "$temp/bin/sleep" <<'EOF'
#!/usr/bin/env bash
echo "$1" >> sleeps
EOF
chmod +x "$temp/gradlew" "$temp/bin/sleep"

run_case() {
  local scenario="$1" expected_status="$2" expected_attempts="$3"
  rm -f "$temp/attempts" "$temp/arguments" "$temp/sleeps" \
    "$temp/build-diagnostics.log" "$temp"/gradle-attempt-*.log
  local status=0
  (
    cd "$temp"
    env -u NOMAD_SIGNING_KEYSTORE_BASE64 -u NOMAD_SIGNING_STORE_PASSWORD \
      -u NOMAD_SIGNING_KEY_ALIAS -u NOMAD_SIGNING_KEY_PASSWORD \
      PATH="$temp/bin:$PATH" RUNNER_TEMP="$temp" SCENARIO="$scenario" \
      bash -e -o pipefail "$script"
  ) > "$temp/output" 2>&1 || status=$?
  [[ "$status" -eq "$expected_status" ]]
  [[ "$(cat "$temp/attempts")" -eq "$expected_attempts" ]]
}

run_case eventual 0 3
[[ "$(wc -l < "$temp/sleeps")" -eq 2 ]]
readarray -t delays < "$temp/sleeps"
((delays[0] >= 10 && delays[0] <= 20))
((delays[1] >= 20 && delays[1] <= 40))
[[ "$(grep -c 'HTTP 429' "$temp/build-diagnostics.log")" -eq 2 ]]
grep -q 'Gradle success' "$temp/build-diagnostics.log"
grep -q 'lintDebug testDebugUnitTest' "$temp/arguments"
if grep -q 'assembleDebug' "$temp/arguments"; then
  echo "APK packaging was selected without signing credentials." >&2
  exit 1
fi

run_case exhausted 24 4
[[ "$(wc -l < "$temp/sleeps")" -eq 3 ]]
readarray -t delays < "$temp/sleeps"
((delays[2] >= 40 && delays[2] <= 80))

run_case compile 17 1
[[ ! -e "$temp/sleeps" ]]

run_case success 0 1
[[ ! -e "$temp/sleeps" ]]

(
  cd "$temp"
  env -u NOMAD_SIGNING_STORE_PASSWORD -u NOMAD_SIGNING_KEY_ALIAS \
    -u NOMAD_SIGNING_KEY_PASSWORD PATH="$temp/bin:$PATH" RUNNER_TEMP="$temp" \
    SCENARIO=success NOMAD_SIGNING_KEYSTORE_BASE64=test \
    bash -e -o pipefail "$script"
) > "$temp/output" 2>&1
if grep -q 'assembleDebug' "$temp/arguments"; then
  echo "APK packaging was selected with incomplete signing credentials." >&2
  exit 1
fi

(
  cd "$temp"
  PATH="$temp/bin:$PATH" RUNNER_TEMP="$temp" SCENARIO=success \
    NOMAD_SIGNING_KEYSTORE_BASE64=test NOMAD_SIGNING_STORE_PASSWORD=test \
    NOMAD_SIGNING_KEY_ALIAS=test NOMAD_SIGNING_KEY_PASSWORD=test \
    bash -e -o pipefail "$script"
) > "$temp/output" 2>&1
grep -q 'lintDebug testDebugUnitTest assembleDebug' "$temp/arguments"
echo "Gradle CI retry tests passed."
