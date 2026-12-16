#!/usr/bin/env bash
# Starts the minified build on an emulator and fails if it never draws, crashes or exits. Release builds run R8, which
# the device tests never see: they install the debug build. Benchmark is the release code under its own application ID,
# signed with the debug key, so it installs beside the app and needs no upload key.
#
# It clears the benchmark app's data and the device's logs, so it runs only on an emulator.
#
# Usage: scripts/smoke-minified.sh [seconds to watch the app once it has drawn, 20 by default]
set -euo pipefail

cd "$(dirname "$0")/.."
serial=$(adb get-serialno)
[[ $serial == emulator-* ]] || { echo "Select a disposable emulator with ANDROID_SERIAL." >&2; exit 1; }
export ANDROID_SERIAL=$serial
package=io.openwaters.slackwater.android.benchmark
reports=app/build/reports/minified-launch
watch=${1:-20}

save_logs() {
    adb logcat -b crash -d -v threadtime > "$reports/crashes.log" || true
    adb logcat -d -v threadtime > "$reports/logcat.log" || true
    adb shell am force-stop "$package" || true
}

# The crash buffer is the device's, so only this app's entries count.
fail_on_crash() {
    adb logcat -b crash -d -v threadtime > "$reports/crashes.log"
    if grep -q "$package" "$reports/crashes.log"; then
        echo "The minified build crashed. See $reports/crashes.log:"
        head -n 60 "$reports/crashes.log"
        exit 1
    fi
}

./gradlew :app:assembleBenchmark
mkdir -p "$reports"
trap save_logs EXIT
adb install -r app/build/outputs/apk/benchmark/app-benchmark.apk
# A first launch, so the app builds its state from nothing as it does after an install from Play.
adb shell pm clear "$package"
# Clearing removes a task left by an earlier run, and the system kills that task's process a moment later. A launch
# inside that moment is killed with it, so wait for the old process to go and the removal to settle.
for _ in $(seq 20); do
    [[ -z "$(adb shell pidof "$package" | tr -d '\r')" ]] && break
    sleep 1
done
sleep 3
# Cleared so that only this launch can supply the lines read below.
adb logcat -b main,system,crash -c

# Without -W: waiting for the launch never returns when the app crashes before it draws. am start exits 0 even when
# the activity is missing, and says so in its output.
adb shell am start -n "$package/io.openwaters.slackwater.android.MainActivity" 2>&1 | tee "$reports/start.txt"
if grep -q '^Error' "$reports/start.txt"; then
    echo "The minified build did not start."
    exit 1
fi

# A process can be alive and stuck before its first frame, which neither a crash nor an exit shows. The frame count
# is the app's own: the system's "Displayed" log line is missing from some launches that draw.
frames=0
SECONDS=0
while ((SECONDS < 60)); do
    fail_on_crash
    # Through a file: a reader that leaves a pipe early would make pipefail read adb's broken pipe as a failure.
    adb shell dumpsys gfxinfo "$package" > "$reports/gfxinfo.txt" || true
    frames=$(awk '/Total frames rendered:/ { print $4 + 0; exit }' "$reports/gfxinfo.txt")
    [[ ${frames:-0} -gt 0 ]] && break
    sleep 1
done
[[ ${frames:-0} -gt 0 ]] || { echo "The minified build drew nothing within 60 seconds of starting."; exit 1; }

sleep "$watch"
fail_on_crash
if [[ -z "$(adb shell pidof "$package" | tr -d '\r')" ]]; then
    echo "The minified build exited within $watch seconds of drawing."
    exit 1
fi
echo "The minified build drew its first screen and stayed up for $watch seconds."
