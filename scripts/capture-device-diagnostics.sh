#!/usr/bin/env bash
# Saves what adb and the emulator know right after a device test run, so a lost device shows whether
# the guest rebooted (uptime, boot_completed), adbd restarted or the adb transport dropped (devices -l).
# Every capture tolerates failure: the device may be gone, and the caller's test status decides the job.
# Usage: capture-device-diagnostics.sh <label>   (writes app/build/reports/device-diagnostics/<label>/)
set -uo pipefail

dir="app/build/reports/device-diagnostics/${1:?label}"
mkdir -p "$dir" || exit 0

# A device stuck in a half-connected state can hang adb, so each command gets a short limit.
capture() {
    local file=$1 limit=$2
    shift 2
    {
        echo "\$ $* ($(date -u +%Y-%m-%dT%H:%M:%SZ))"
        timeout "$limit" "$@" 2>&1
        echo "exit status: $?"
    } >"$dir/$file" 2>&1
}

# Host side: whether adb still lists the device, and whether the emulator process is alive.
capture host-adb-devices.txt 10 adb devices -l
# The bracket keeps the pattern from matching timeout's own command line.
capture host-emulator-processes.txt 5 pgrep -a -f '[q]emu-system'
capture host-emulator-status.txt 10 adb emu avd status
capture state.txt 10 adb get-state

# Guest side.
capture boot-completed.txt 10 adb shell getprop sys.boot_completed
capture uptime.txt 10 adb shell uptime
capture adbd-pid.txt 10 adb shell pidof adbd
# adb logcat waits for a missing device instead of failing, so it runs only while adb reports one.
if grep -qx device "$dir/state.txt"; then
    capture logcat.txt 30 adb logcat -b crash -b system -b main -d -v threadtime -t 5000
else
    echo "Skipped: adb did not report the device as connected (see state.txt)." >"$dir/logcat.txt"
fi
# google_apis images may refuse dmesg to the shell user; userdebug builds allow it through su.
capture dmesg.txt 15 adb shell 'dmesg 2>/dev/null || su 0 dmesg'
exit 0
