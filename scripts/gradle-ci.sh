#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-2.0-only
# Copyright (C) 2026 denartes

set -euo pipefail

max_attempts=4
build_tasks=(lintDebug testDebugUnitTest)
if [[ -n "${NOMAD_SIGNING_KEYSTORE_BASE64:-}" &&
      -n "${NOMAD_SIGNING_STORE_PASSWORD:-}" &&
      -n "${NOMAD_SIGNING_KEY_ALIAS:-}" &&
      -n "${NOMAD_SIGNING_KEY_PASSWORD:-}" ]]; then
  build_tasks+=(assembleDebug)
fi

for ((attempt = 1; attempt <= max_attempts; attempt++)); do
  attempt_log="${RUNNER_TEMP:?RUNNER_TEMP must be set}/gradle-attempt-$attempt.log"
  : > "$attempt_log"
  echo "Gradle build attempt $attempt/$max_attempts"
  set +e
  ./gradlew --no-daemon --stacktrace --console plain \
    "${build_tasks[@]}" 2>&1 |
    tee "$attempt_log" | tee -a build-diagnostics.log
  pipeline_status=("${PIPESTATUS[@]}")
  set -e
  gradle_status=${pipeline_status[0]}
  if ((gradle_status == 0)); then
    if ((pipeline_status[1] != 0 || pipeline_status[2] != 0)); then
      echo "Unable to write build diagnostics."
      exit 1
    fi
    exit 0
  fi
  if ! grep -Eiq \
    'HTTP (429|5[0-9][0-9])|status code (429|5[0-9][0-9])|Too Many Requests|Read timed out|Connection reset|UnknownHostException|Temporary failure in name resolution|Could not resolve host|connect timed out|Connection timed out|Remote host terminated the handshake|Could not GET.*(429|5[0-9][0-9])' \
    "$attempt_log"; then
    echo "Gradle failed with status $gradle_status; failure is not a recognized transient repository/network error."
    exit "$gradle_status"
  fi
  if ((attempt == max_attempts)); then
    echo "Gradle dependency resolution still fails after $max_attempts attempts."
    exit "$gradle_status"
  fi
  base_delay=$((10 * (2 ** (attempt - 1))))
  delay=$((base_delay + RANDOM % (base_delay + 1)))
  echo "Transient repository/network failure detected; retrying in ${delay}s."
  sleep "$delay"
done
