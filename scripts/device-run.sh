#!/usr/bin/env bash
set -euo pipefail

# Helpers for the physical-device runbook in docs/validation/device-runbook.md.
# Select the device with ANDROID_SERIAL when more than one is attached.

usage() {
    cat >&2 <<'EOF'
Usage: scripts/device-run.sh <command> [args]

  conditions                 Print the device and run conditions as a Markdown table.
  install-debug              Build and install the debug app.
  install-benchmark          Build and install the optimized target and the Macrobenchmark APKs.
  benchmark <filter> <dir>   Run Macrobenchmark classes or methods, then save the results,
                             instrumentation output and conditions in a new folder under <dir>.
  network <state>            online, offline, datasaver-on or datasaver-off.
  talkback on|off            Turn TalkBack on or off. Replaces any other enabled accessibility service.
  greyscale on|off           Turn the system greyscale colour correction on or off.
  rtl on|off                 Force right-to-left layout and restart the app.
  animations on|off          Set the window, transition and animator duration scales to 1 or 0.
  font <scale>               Set the system font scale, for example 1.0 or 2.0.
  reset                      Restore font scale 1.0, animations, left-to-right layout, colour and network.
EOF
    exit 2
}

APP=io.openwaters.slackwater.android
TARGET=$APP.benchmark
RUNNER=io.openwaters.slackwater.benchmark/androidx.test.runner.AndroidJUnitRunner
MEDIA=/sdcard/Android/media/io.openwaters.slackwater.benchmark
ROOT=$(cd "$(dirname "$0")/.." && pwd)

serial=${ANDROID_SERIAL:-$(adb get-serialno)}
export ANDROID_SERIAL=$serial
sh_() { adb -s "$serial" shell "$@" | tr -d '\r'; }
setting() { local value; value=$(sh_ settings get "$1" "$2"); [[ $value == null ]] && echo unset || echo "$value"; }

version_of() {
    local info
    info=$(sh_ dumpsys package "$1")
    info=$(grep -m1 -E '^ +versionName=' <<<"$info" || true)
    [[ -n $info ]] && echo "${info##*=}" || echo "not installed"
}

conditions() {
    # Capture whole dumps before searching them: an early grep exit would break the adb pipe under pipefail.
    local battery thermal refresh hinge sha
    battery=$(sh_ dumpsys battery)
    thermal=$(sh_ dumpsys thermalservice)
    thermal=$(grep -m1 'Thermal Status' <<<"$thermal" | sed 's/.*: //' || true)
    refresh=$(sh_ dumpsys display)
    refresh=$(grep -m1 -o 'renderFrameRate [0-9.]*' <<<"$refresh" | sed 's/renderFrameRate //' || true)
    hinge=$(sh_ dumpsys sensorservice)
    hinge=$(grep -ci 'hinge' <<<"$hinge" || true)
    sha=$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)
    local dirty=""
    [[ -n $(git -C "$ROOT" status --porcelain 2>/dev/null) ]] && dirty=" (uncommitted changes)"
    cat <<EOF
| Condition | Value |
|---|---|
| Date (UTC) | $(date -u +%Y-%m-%dT%H:%M:%SZ) |
| Device | $(sh_ getprop ro.product.manufacturer) $(sh_ getprop ro.product.model) ($serial) |
| Android | $(sh_ getprop ro.build.version.release), API $(sh_ getprop ro.build.version.sdk), build $(sh_ getprop ro.build.id) |
| Fingerprint | $(sh_ getprop ro.build.fingerprint) |
| Display | $(sh_ wm size | tail -1 | sed 's/.*: //'), $(sh_ wm density | tail -1 | sed 's/.*: //') dpi, ${refresh:-unknown} Hz |
| Hinge angle sensor | $( (( ${hinge:-0} > 0 )) && echo present || echo absent) |
| Battery | $(grep -m1 ' level:' <<<"$battery" | sed 's/.*: //')%, $(( $(grep -m1 ' temperature:' <<<"$battery" | sed 's/.*: //') / 10 )) °C, AC $(grep -m1 'AC powered:' <<<"$battery" | sed 's/.*: //'), USB $(grep -m1 'USB powered:' <<<"$battery" | sed 's/.*: //') |
| Thermal status | ${thermal:-unknown} (0 is none) |
| Airplane mode | $(setting global airplane_mode_on) |
| Data Saver | $(sh_ cmd netpolicy get restrict-background | sed 's/.*: //') |
| System locale | $(setting system system_locales) |
| Font scale | $(setting system font_scale) |
| Animator duration scale | $(setting global animator_duration_scale) |
| Force RTL | $(setting global debug.force_rtl) |
| Greyscale correction | $(setting secure accessibility_display_daltonizer_enabled) |
| Accessibility services | $(setting secure enabled_accessibility_services) |
| TalkBack | $(version_of com.google.android.marvin.talkback) |
| Debug app | $(version_of $APP) |
| Benchmark target | $(version_of $TARGET) |
| Git commit | $sha$dirty |
EOF
}

benchmark() {
    local filter=$1 out
    out="$2/$(date -u +%Y%m%dT%H%M%SZ)"
    mkdir -p "$out"
    local extra=()
    # Macrobenchmark refuses emulators unless told otherwise; their numbers only check the harness.
    [[ $serial == emulator-* ]] && extra=(-e androidx.benchmark.suppressErrors EMULATOR)
    conditions >"$out/conditions-before.md"
    sh_ rm -rf "$MEDIA" >/dev/null
    local status=0
    adb -s "$serial" shell am instrument -w -e class "$filter" ${extra[@]+"${extra[@]}"} \
        -e androidx.benchmark.output.enable true "$RUNNER" 2>&1 | tr -d '\r' | tee "$out/instrument.txt" || status=$?
    conditions >"$out/conditions-after.md"
    adb -s "$serial" pull "$MEDIA/." "$out/" >/dev/null || echo "No benchmark output on the device." >&2
    if (( status != 0 )) || ! grep -q '^OK (' "$out/instrument.txt"; then
        echo "The benchmark failed. Output is in $out." >&2
        exit 1
    fi
    echo "Saved results in $out"
}

network() {
    case $1 in
        online)
            sh_ cmd connectivity airplane-mode disable
            sh_ svc wifi enable
            sh_ svc data enable ;;
        offline)
            sh_ cmd connectivity airplane-mode enable
            sh_ svc wifi disable
            sh_ svc data disable ;;
        datasaver-on) sh_ cmd netpolicy set restrict-background true ;;
        datasaver-off) sh_ cmd netpolicy set restrict-background false ;;
        *) usage ;;
    esac
}

on_off() { [[ ${1:-} == on || ${1:-} == off ]] || usage; }

case ${1:-} in
    conditions) conditions ;;
    install-debug) (cd "$ROOT" && ./gradlew -q :app:installDebug) ;;
    install-benchmark)
        (cd "$ROOT" && ./gradlew -q :app:assembleBenchmark :benchmark:assembleBenchmark)
        adb -s "$serial" install -r "$ROOT/app/build/outputs/apk/benchmark/app-benchmark.apk"
        adb -s "$serial" install -r -t "$ROOT/benchmark/build/outputs/apk/benchmark/benchmark-benchmark.apk"
        shasum -a 256 "$ROOT/app/build/outputs/apk/benchmark/app-benchmark.apk" \
            "$ROOT/benchmark/build/outputs/apk/benchmark/benchmark-benchmark.apk" ;;
    benchmark) [[ $# -eq 3 ]] || usage; benchmark "$2" "$3" ;;
    network) [[ $# -eq 2 ]] || usage; network "$2" ;;
    talkback)
        on_off "${2:-}"
        if [[ $2 == on ]]; then
            sh_ settings put secure enabled_accessibility_services \
                com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService
            sh_ settings put secure accessibility_enabled 1
        else
            sh_ settings delete secure enabled_accessibility_services >/dev/null
            sh_ settings put secure accessibility_enabled 0
        fi ;;
    greyscale)
        on_off "${2:-}"
        if [[ $2 == on ]]; then
            sh_ settings put secure accessibility_display_daltonizer 0
            sh_ settings put secure accessibility_display_daltonizer_enabled 1
        else
            sh_ settings put secure accessibility_display_daltonizer_enabled 0
        fi ;;
    rtl)
        on_off "${2:-}"
        sh_ settings put global debug.force_rtl "$([[ $2 == on ]] && echo 1 || echo 0)"
        sh_ am force-stop "$APP" ;;
    animations)
        on_off "${2:-}"
        scale=$([[ $2 == on ]] && echo 1 || echo 0)
        for name in window_animation_scale transition_animation_scale animator_duration_scale; do
            sh_ settings put global "$name" "$scale"
        done ;;
    font) [[ $# -eq 2 ]] || usage; sh_ settings put system font_scale "$2" ;;
    reset)
        sh_ settings put system font_scale 1.0
        for name in window_animation_scale transition_animation_scale animator_duration_scale; do
            sh_ settings put global "$name" 1
        done
        sh_ settings put global debug.force_rtl 0
        sh_ settings put secure accessibility_display_daltonizer_enabled 0
        network datasaver-off
        network online
        sh_ am force-stop "$APP" ;;
    *) usage ;;
esac
