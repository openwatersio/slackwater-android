#!/usr/bin/env bash
set -euo pipefail

# Helpers for the Canadian download device runbook, docs/validation/canadian-device-runbook.md.
# Works on a handset or an emulator; select one with ANDROID_SERIAL when several are attached.
# Reading saved models and killing the process need a debuggable (debug) build.

package=io.openwaters.slackwater.android
job=2403

usage() {
    cat >&2 <<'EOF'
Usage: scripts/canadian-device.sh <command>
  info                      handset, Android version and build, installed app version
  state                     network, Data Saver, Private DNS, standby bucket, process, background job and notification, saved models
  watch [seconds]           one status line every N seconds (default 15) until Ctrl-C
  net offline|online|wifi|cellular
                            airplane mode on; everything on; Wi-Fi only; mobile data only
  datasaver on|off          Android Data Saver
  kill                      kill the app's process as a low-memory kill would
  force-stop                force-stop the app, as Settings > Apps > Force stop does
  task-stop                 stop the app as the Task Manager's Stop does
  stop-job                  stop the background job as the system would
  shot <file.png>           save a screenshot
  logs [file]               the app's and JobScheduler's log lines since boot
  pull <dir>                copy saved models and IWLS week caches into <dir>
EOF
    exit 2
}

device() {
    adb get-state >/dev/null 2>&1 || { echo "No device, or several: set ANDROID_SERIAL." >&2; exit 1; }
}

sh_() { adb shell "$@" | tr -d '\r'; }

debuggable() {
    adb shell run-as "$package" true >/dev/null 2>&1 || {
        echo "run-as failed: install the debug build (./gradlew :app:installDebug)." >&2
        exit 1
    }
}

network() {
    local default
    default=$(sh_ dumpsys connectivity | python3 -I -c '
import re, sys
text = sys.stdin.read()
m = re.search(r"Active default network: (\S+)", text)
if not m or m.group(1) == "none":
    print("none"); sys.exit()
agent = re.search(r"NetworkAgentInfo\{network\{" + m.group(1) + r"\}.*", text)
caps = re.search(r"Transports: (\S+) Capabilities: (\S+)", agent.group(0)) if agent else None
if not caps:
    print("network " + m.group(1)); sys.exit()
flags = caps.group(2).split("&")
words = [caps.group(1).lower(), "unmetered" if "NOT_METERED" in flags else "metered",
         "validated" if "VALIDATED" in flags else "not validated"]
if "NOT_VPN" not in flags: words.append("vpn")
print(", ".join(words))')
    echo "network:     default $default"
    echo "airplane:    $(sh_ cmd connectivity airplane-mode)"
    echo "data saver:  $(sh_ cmd netpolicy get restrict-background | sed 's/.*: //')"
    echo "private dns: $(sh_ settings get global private_dns_mode) $(sh_ settings get global private_dns_specifier)"
    echo "standby:     $(sh_ am get-standby-bucket "$package")"
}

job_state() {
    local dump
    dump=$(sh_ dumpsys jobscheduler "$package" 2>/dev/null || true)
    if ! grep -q "JOB #u[0-9a-z]*/$job:" <<<"$dump"; then
        echo none
    elif sed -n '/^Active jobs:/,/^Idle contexts/p' <<<"$dump" | grep -q "#u[0-9a-z]*/$job "; then
        echo running
    else
        echo pending
    fi
}

notification_text() {
    sh_ dumpsys notification --noredact | python3 -I -c '
import re, sys
text = sys.stdin.read()
for block in re.split(r"\n\s*NotificationRecord\(", text):
    if "pkg='"$package"'" in block and "id='"$job"'" in block:
        title = re.search(r"android\.title=String \((.*)\)", block)
        body = re.search(r"android\.text=String \((.*)\)", block)
        progress = re.search(r"android\.progress=Integer \((\d+)\)", block)
        maximum = re.search(r"android\.progressMax=Integer \((\d+)\)", block)
        parts = [m.group(1) for m in (title, body) if m]
        if progress and maximum: parts.append("bar " + progress.group(1) + "/" + maximum.group(1))
        print(" | ".join(parts) or "shown"); break
else:
    print("none")'
}

count_files() {
    adb shell run-as "$package" sh -c "'ls $1 2>/dev/null | grep -vc ^week- || true'" | tr -d '\r'
}

summarize() {
    python3 -I - "$1" <<'PY'
import json, os, sys, time
root = sys.argv[1]
models = os.path.join(root, "no_backup", "models")
def stamp(path): return time.strftime("%H:%M:%S", time.localtime(os.path.getmtime(path)))
print("saved models:")
names = sorted(n for n in os.listdir(models) if n.endswith(".json")) if os.path.isdir(models) else []
if not names: print("  none")
for name in names:
    path = os.path.join(models, name)
    try:
        record = json.load(open(path))
    except ValueError:
        print(f"  {name}: unreadable"); continue
    if name.endswith(".tide-preview.json"):
        samples = record.get("samples", [])
        detail = f"{len(samples)} samples, {samples[0]['time']} to {samples[-1]['time']}" if samples else "no samples"
    elif name.endswith(".online.json"):
        times = record.get("times", [])
        detail = f"{len(times)} samples" + (f", {times[0]} to {times[-1]}" if times else "")
    else:
        parts = [f"fitDays {record['fitDays']:g}"] if "fitDays" in record else []
        if "recipe" in record: parts.append(f"recipe {record['recipe']}")
        parts.append(f"{len(record.get('constituents', []))} constituents")
        detail = ", ".join(parts)
    print(f"  {name} (written {stamp(path)}): {detail}")
for folder in ("tide-fit-weeks", "current-fit-weeks"):
    path = os.path.join(root, "cache", folder)
    weeks = {}
    for name in os.listdir(path) if os.path.isdir(path) else []:
        if not name.startswith("v1-"): continue
        station, start, _ = name[3:].rsplit("-", 2)
        weeks.setdefault(station, []).append((int(start), os.path.getmtime(os.path.join(path, name))))
    print(f"{folder}:")
    if not weeks: print("  none")
    for station, entries in sorted(weeks.items()):
        starts = sorted(s for s, _ in entries)
        written = sorted(m for _, m in entries)
        day = lambda s: time.strftime("%Y-%m-%d", time.gmtime(s))
        clock = lambda m: time.strftime("%H:%M:%S", time.localtime(m))
        print(f"  {station}: {len(entries)} weeks from {day(starts[0])} to {day(starts[-1])}, written {clock(written[0])} to {clock(written[-1])}")
PY
}

copy_files() {
    mkdir -p "$1"
    adb exec-out run-as "$package" tar -cf - no_backup/models cache/tide-fit-weeks cache/current-fit-weeks 2>/dev/null \
        | tar -xf - -C "$1" 2>/dev/null || true
}

[[ $# -ge 1 ]] || usage
command=$1
shift
device
case $command in
    info)
        echo "handset:     $(sh_ getprop ro.product.manufacturer) $(sh_ getprop ro.product.model)"
        echo "android:     $(sh_ getprop ro.build.version.release) (API $(sh_ getprop ro.build.version.sdk))"
        echo "build:       $(sh_ getprop ro.build.fingerprint)"
        echo "app:         $(sh_ dumpsys package "$package" | grep -m1 -o 'versionName=[^ ]*' || echo 'not installed')," \
            "$(sh_ dumpsys package "$package" | grep -m1 -o 'versionCode=[0-9]*' || true)," \
            "$(adb shell run-as "$package" true >/dev/null 2>&1 && echo debuggable || echo 'not debuggable')"
        ;;
    state)
        echo "time:        $(date '+%Y-%m-%d %H:%M:%S %Z')"
        network
        echo "process:     $(sh_ pidof "$package" || echo 'not running')"
        echo "job $job:    $(job_state)"
        echo "notification $(notification_text)"
        debuggable
        scratch=$(mktemp -d)
        trap 'rm -rf "$scratch"' EXIT
        copy_files "$scratch"
        summarize "$scratch"
        ;;
    watch)
        interval=${1:-15}
        debuggable
        echo "time      process  job      models  weeks  notification"
        while true; do
            weeks=$(( $(count_files cache/tide-fit-weeks) + $(count_files cache/current-fit-weeks) ))
            printf '%s  %-7s  %-7s  %6s  %5s  %s\n' "$(date +%H:%M:%S)" "$(sh_ pidof "$package" || echo -)" \
                "$(job_state)" "$(count_files no_backup/models)" "$weeks" "$(notification_text)"
            sleep "$interval"
        done
        ;;
    net)
        case ${1:-} in
            offline) sh_ cmd connectivity airplane-mode enable ;;
            online) sh_ cmd connectivity airplane-mode disable; sh_ svc wifi enable; sh_ svc data enable ;;
            wifi) sh_ cmd connectivity airplane-mode disable; sh_ svc data disable; sh_ svc wifi enable ;;
            cellular) sh_ cmd connectivity airplane-mode disable; sh_ svc wifi disable; sh_ svc data enable ;;
            *) usage ;;
        esac
        # Give the new default network a moment to validate before reporting it.
        sleep 5
        network
        ;;
    datasaver)
        case ${1:-} in
            on) sh_ cmd netpolicy set restrict-background true ;;
            off) sh_ cmd netpolicy set restrict-background false ;;
            *) usage ;;
        esac
        network
        ;;
    kill)
        debuggable
        pid=$(sh_ pidof "$package") || { echo "The app is not running." >&2; exit 1; }
        adb shell run-as "$package" kill -9 "$pid"
        echo "Killed process $pid at $(date +%H:%M:%S)."
        ;;
    force-stop)
        sh_ am force-stop "$package"
        echo "Force-stopped at $(date +%H:%M:%S)."
        ;;
    task-stop)
        # The Task Manager's Stop calls the same stopAppForUser as this command.
        sh_ am stop-app "$package"
        echo "Stopped as the Task Manager does at $(date +%H:%M:%S)."
        ;;
    shot)
        [[ $# -eq 1 ]] || usage
        mkdir -p "$(dirname "$1")"
        adb exec-out screencap -p >"$1"
        echo "Saved $1."
        ;;
    stop-job)
        sh_ cmd jobscheduler timeout "$package" "$job"
        echo "job $job:    $(job_state)"
        ;;
    logs)
        out=${1:-/dev/stdout}
        # The app's own tags, plus the system's lines about its process and jobs (starts, kills, job stops).
        sh_ logcat -d -v threadtime -b main,system,crash \
            | grep -E " [VDIWEF] (Slackwater|ModelStore|StationDetail) *:| E AndroidRuntime *:| [VDIWEF] (ActivityManager|JobScheduler[A-Za-z.]*|JobServiceContext) *:.*${package//./\\.}" \
            | grep -vE "manifest association|freezing|unfroze" >"$out" || true
        [[ $out == /dev/stdout ]] || echo "Wrote $(wc -l <"$out" | tr -d ' ') lines to $out."
        ;;
    pull)
        [[ $# -eq 1 ]] || usage
        debuggable
        copy_files "$1"
        summarize "$1"
        ;;
    *) usage ;;
esac
