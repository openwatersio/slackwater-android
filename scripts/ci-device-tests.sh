#!/usr/bin/env bash
set -e

# Match the location reported by the test provider because API 26 also delivers the emulator's own position.
adb emu geo fix -140.0 30.0
./gradlew :app:installDebug :app:installDebugAndroidTest
mkdir -p app/build/reports
bash -o pipefail -c './scripts/test-location-prompt.sh 2>&1 | tee app/build/reports/location-prompt.log' ||
    touch "$RUNNER_TEMP/location-prompt.failed"
adb logcat -b crash -d -v threadtime > app/build/reports/location-prompt-crashes.log

# API 26's connected-test installer requires both packages to be absent.
adb uninstall io.openwaters.slackwater.android.test
adb uninstall io.openwaters.slackwater.android

status=0
./gradlew :app:connectedDebugAndroidTest || status=$?
./scripts/capture-device-diagnostics.sh connected || true
if ((status != 0)); then
    exit "$status"
fi

if [[ "$1" == "37.0" ]]; then
    cp -R app/build/reports/androidTests app/build/reports/androidTests-enabled
    cp -R app/build/outputs/androidTest-results app/build/outputs/androidTest-results-enabled
    ./gradlew -PpremiumEnabled=false :app:connectedDebugAndroidTest \
        -Pandroid.testInstrumentationRunnerArguments.class=io.openwaters.slackwater.android.premium.PremiumLinkTest,io.openwaters.slackwater.android.map.FreeDayControlTest,io.openwaters.slackwater.android.calendars.CalendarSettingsTest,io.openwaters.slackwater.android.sharing.StationScheduleTest,io.openwaters.slackwater.android.stations.ListFooterTest ||
        status=$?
    ./scripts/capture-device-diagnostics.sh premium-disabled || true
    exit "$status"
fi
