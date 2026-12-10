# Canadian downloads on a handset

This runbook covers the checks for [Android #9](https://github.com/openwatersio/slackwater-android/issues/9) that need a physical device: the limited official-IWLS download smoke test, and background continuation on Android 14 and later. Each section names the handset it needs, how to set it up, what to tap and watch, what to record, and the rule that decides pass or fail. Results go into the evidence docs: [Canadian tide previews](canadian-tide-preview.md), [online current gates](canadian-online-gates.md) and [background downloads](background-downloads.md).

`scripts/canadian-device.sh` does the adb work: network and Data Saver changes, process kills, the background job's state, a summary of saved models and IWLS week caches, timed status lines and log capture. Run it with no arguments for its commands. Reading models and killing the process need the debug build.

## Before the session

**Handset.** One Android 14 or later phone with a SIM and mobile data covers every section. An Android 13 or earlier phone is optional, for the foreground-only check and the IWLS certificate check at the end of section 2. Record the handset with `scripts/canadian-device.sh info`.

**Computer.** Turn on Developer options and USB debugging, connect the phone and accept the prompt. When an emulator is also attached, set `ANDROID_SERIAL` to the phone's serial from `adb devices`.

**Build.** Install the debug build of the commit under test from a clean checkout:

```sh
node scripts/sync-upstream.mjs
./gradlew :app:installDebug
```

The debug and release builds share an application ID but not a signing key, so switching between them means uninstalling, which clears the app's data. A release candidate downloads and runs background jobs the same way, but `run-as` cannot read its files, so these checks use the debug build. Record the commit with `git rev-parse --short HEAD`.

**Clean state.** Start from no saved models, grant the permissions the first launch would ask for, and make sure Slackwater is not on the Data Saver allowlist:

```sh
adb shell pm clear io.openwaters.slackwater.android
adb shell pm grant io.openwaters.slackwater.android android.permission.ACCESS_FINE_LOCATION
adb shell pm grant io.openwaters.slackwater.android android.permission.POST_NOTIFICATIONS
scripts/canadian-device.sh state
```

`state` should list no saved models and no week caches. In Settings > Apps > Slackwater > Mobile data, "Unrestricted data" stays off. Open the app once and go through the first-run tour, so it does not cover the station pages later.

**Opening a station.** Use Search, or open its page from the computer:

```sh
adb shell am start -a android.intent.action.VIEW -d https://slackwater.xyz/tides/victoria io.openwaters.slackwater.android
adb shell am start -a android.intent.action.VIEW -d https://slackwater.xyz/currents/johnstone-strait-central io.openwaters.slackwater.android
adb shell am start -a android.intent.action.VIEW -d https://slackwater.xyz/currents/malibu-rapids io.openwaters.slackwater.android
```

**Recording.** Keep a log of each section as you go: start a timed status log in a second terminal with `scripts/canadian-device.sh watch 10 | tee watch-<section>.log`, save screenshots with `scripts/canadian-device.sh shot docs/validation/evidence/canadian-device/<name>.png`, and save the logs at the end of each section with `scripts/canadian-device.sh logs logcat-<section>.txt`. The week caches are named by IWLS station ID, not by Slackwater station.

## Before a phone arrives

The API 37 emulator already ran parts of this runbook; the times quoted in 1a, 1b and 2c come from it. Results from an emulator go in the evidence docs marked as emulator runs; they don't tick #9.

- **Can run now:** 1a to 1e; 1f's offline and online steps, without the Wi-Fi to cellular handoff; 1g, with the emulator's simulated cellular network; 2a, 2b and 2d; 2e's standby bucket step; and the Android 13 and earlier check, on an emulator image of that version.
- **Must wait for a phone:** 1f's handoff on a real radio, 2c's Task Manager Stop button, 2e's battery setting under the vendor's battery management, 2f's always-on VPN, 2g's Private DNS stall, and section 3's release-candidate run on the handset.

**Testers.** The steps of 1d, 1f, 1g and 2a to 2c that need only the phone's screen are also in the [tester group's pinned post](tester-group.md#the-pinned-post), for closed testers on a Play build. Their results settle what the screen shows; the file checks here still need the debug build.

## 1. Official IWLS download smoke test

Any handset, Android 8 or later, on Wi-Fi unless a step says otherwise. Run the parts in order: the offline and interruption checks reuse what the first parts download. Opening a station's page can promote it into the automatic queue and start its download before you tap anything; that counts as the same request.

### 1a. Tide preview and full fit

Victoria (Inner Harbour) is a Canadian tide port with no saved model after the clean start.

1. Open Victoria. Tap **Download for offline use** if the page shows it.
2. Watch the page. It reads "Downloading" with a progress bar and Cancel, then shows the chart with a progress bar under it and "Downloading data for more accurate predictions." Take a screenshot.
3. Try to pick a date. Date picking stays disabled while only the preview is saved.
4. Leave the page open until the download notice goes away and the weekday picker appears. Take a screenshot.
5. Run `scripts/canadian-device.sh state`.

Record the time of the tap, and the write times of `chs-victoria.tide-preview.json` and `chs-victoria.tide.json` from `state`. Record the preview's sample count and first and last times, and the week cache's span.

Pass when the preview runs seven elapsed days from 48 hours before Victoria's local midnight in 15-minute samples (673 when complete) and covers now; the page shows the preview while the fit downloads; and the fitted model replaces it on the page without leaving it. The rules are in [Canadian tide previews](canadian-tide-preview.md) and [CHS data model](https://github.com/openwatersio/slackwater-ios/blob/96567d88e93baad6cee27ef533a1e99aa1a2f2a0/docs/chs-data-model.md). Fail on a gap, a chart that ends before now, or a page that needs to be reopened to show the fit.

The API 37 emulator, on November 30, 2026, saved Victoria's fit 56 seconds after its page opened.

### 1b. A current gate's provisional-to-final fit

Johnstone Strait - Central is a fitted current gate whose evidence allows a provisional answer from the first 60 days while the rest of its 210-day window downloads.

1. Start `scripts/canadian-device.sh watch 10` in a second terminal.
2. Open Johnstone Strait - Central. Tap **Download for offline use** if shown. The page reads "No saved predictions are available for this station." and "Downloading".
3. When `chs-johnstone-strait-central.current.json` first appears in `state` with `fitDays 60`, take a screenshot. The page shows readings marked approximate (`~`), "Slack at Johnstone Strait - Central can differ from the CHS prediction by up to" a number of minutes, "Additional data is required to improve accuracy", and Downloading with Cancel.
4. Keep the page open until `state` shows `fitDays 210`. Take a screenshot.

Record the time of the tap, the write time of each `fitDays` value and the current week cache's span.

Pass when the provisional model appears while the download continues, then the final model replaces it and the page shows plain readings with no approximate marks, no slack-difference sentence and no download controls. The rule is in [CHS data model](https://github.com/openwatersio/slackwater-ios/blob/96567d88e93baad6cee27ef533a1e99aa1a2f2a0/docs/chs-data-model.md) (fitted current gates). Fail when the page waits for the full window before showing anything, or keeps the provisional notice after `fitDays 210`.

On the emulator the provisional model landed 25 seconds after the page opened and the final one 147 seconds after.

### 1c. A derived gate's reference tide

Malibu Rapids takes its slack times from Point Atkinson's tide with fixed lags, so it needs Point Atkinson's fitted model and nothing of its own.

1. Open Malibu Rapids. The page reads "No saved predictions are available for this station." with **Download for offline use**.
2. Tap it. The waiting page shows the reference tide's status, such as "Queued" or "Downloading".
3. Wait for `chs-point-atkinson.tide.json` in `state`. The page then shows the strip with "Shape only", "No speed" and "Point Atkinson tides". Take a screenshot.

Record the write time of `chs-point-atkinson.tide.json`, and whether a `chs-point-atkinson.tide-preview.json` was written.

Pass when Point Atkinson's fitted tide is saved without a preview of its own, unless Point Atkinson was also requested directly, and Malibu Rapids resolves from it without being reopened. Fail when Malibu Rapids stays empty after the reference model is saved.

### 1d. Offline reuse

1. Run `scripts/canadian-device.sh net offline`, then `scripts/canadian-device.sh force-stop`.
2. Open Victoria, Johnstone Strait - Central and Malibu Rapids in turn. Take a screenshot of each.
3. Open Arran Rapids, an online gate, at <https://slackwater.xyz/currents/arran-rapids> if it was opened online earlier, and record its "Offline through" date.
4. Run `scripts/canadian-device.sh net online`.

Pass when every page shows the same chart as online, read from disk, with no download row. Fail on "No saved predictions" for any station saved in 1a to 1c.

### 1e. Interruption and process death

Run this on a station with no saved model, so there is a download to interrupt: clear the app's data before each round, as in [Before the session](#before-the-session).

1. Start `scripts/canadian-device.sh watch 5`. Open Johnstone Strait - Central and start its download.
2. After the provisional model is saved and while the weeks count is still rising, run `scripts/canadian-device.sh state` and keep its output, then `scripts/canadian-device.sh kill`. This is the low-memory kill.
3. Wait a minute. The weeks count stays flat and no notification appears.
4. Open the app again, and the station. Without tapping anything, the page shows the provisional model and "Downloading". Wait for `fitDays 210`.
5. Run `state` again and compare the current week cache's write times with step 2.
6. Repeat steps 1 to 5 twice: once swiping the app away from Recents in place of `kill`, and once with Settings > Apps > Slackwater > Force stop.

Record each interruption's time, the weeks saved before it, and the first new week write after reopening.

Pass when completed work survives each interruption: the provisional model reads on reopening, the request resumes by itself, the weeks saved before the interruption keep their old write times, and only the missing weeks are fetched. Fail when a saved week is fetched again, the request is forgotten, or the provisional model disappears.

### 1f. Network loss

1. Start a download as in 1e, with the watch running.
2. While weeks are still arriving, run `scripts/canadian-device.sh net offline`. The station page reads "Waiting for signal". A pending station card reads "Not downloaded" and TalkBack explains that it needs signal.
3. After a minute, run `scripts/canadian-device.sh net online`. Record how long the download takes to start again.
4. Repeat with the phone on both Wi-Fi and mobile data, turning Wi-Fi off in Quick Settings mid-download so the phone hands over to cellular.

Pass when the download pauses without failing, resumes within seconds of a validated network, and keeps every week it had. A handoff may cost one request, which then retries; it must not lose saved weeks or leave the row at "Download failed". The emulator check of the handoff is in [online current gates](canadian-online-gates.md).

### 1g. Data Saver on a metered connection

1. Clear the app's data, then run `scripts/canadian-device.sh net cellular` and `scripts/canadian-device.sh datasaver on`. `state` shows the default network as cellular and metered, with Data Saver enabled.
2. Open Vancouver (Burrard Inlet) and tap **Download for offline use**. The page reads "Waiting for an unrestricted network". Leave it for two minutes: the weeks count stays flat and nothing is saved.
3. Press Home. On Android 14 and later, `state` shows no background job.
4. Run `scripts/canadian-device.sh net wifi`, with Data Saver still on, and open the app. The download starts and saves the preview and the fit.
5. Run `scripts/canadian-device.sh datasaver off` and `scripts/canadian-device.sh net online`.

Pass when nothing transfers on metered cellular with Data Saver on, the request survives, and it completes on unmetered Wi-Fi. Online gates also skip their quiet daily refresh under Data Saver. Fail on any week or model written while metered with Data Saver on.

## 2. Background continuation on Android 14 and later

An Android 14 or later handset. Android grants the run through a user-initiated data transfer job, job and notification ID 2403. The phone must be able to see Canadian stations in a selection that continues in the background:

- **All current stations** works anywhere: it continues while a fitted current gate or a derived gate's reference tide downloads. Use it unless the phone is near Canadian waters.
- **Within 25 km** and **Within 150 km** need a location fix near Canadian stations, such as Victoria or Vancouver. Away from them, a mock location app selected in Developer options can stand in.

Automatic Nearby alone never starts a background run. Clear the app's data before each part that needs fresh downloads.

### 2a. The run continues, with progress

1. Open the app. At the bottom of the station list, tap the downloads row (read aloud as "Offline downloads"). Select **All current stations**.
2. Within a few seconds `state` shows the job pending or running and the notification "Downloading" with "Stations ready:" and a progress bar.
3. Press Home. Start `scripts/canadian-device.sh watch 30 | tee watch-2a.log` and leave the phone alone, screen off, until the notification goes away.
4. Take a screenshot of the notification shade partway through.

Record the time Home was pressed, the ready count every few minutes, the time the notification went away and the job's state then. Note any OEM battery prompt.

Pass when the ready count keeps rising with the app in the background and the screen off, and the run ends on its own with the notification removed and no job left. Fail when progress stops while the app is in the background with work left and a network up.

### 2b. Notification Cancel

1. Start a run as in 2a and press Home.
2. Pull down the shade and tap **Cancel** on the Downloading notification.
3. Watch for five minutes with the app in the background: the notification and the job stay gone and no models are written.
4. Open the app. Returning ends the Cancel: the foreground queue goes on downloading, a new job is scheduled, and pressing Home continues the run with the notification back.
5. With the app on screen and a run going, Cancel from the shade. Watch for 80 seconds without leaving the app: the queue keeps downloading in the foreground but no job is scheduled. Rotate the phone: still no job.
6. Press Home and open the app again. A new job is scheduled.

Pass when Cancel ends the run at once, nothing restarts it in the background, a rotation does not undo it, and the next visit to the app resumes the downloads without losing finished stations.

### 2c. Task Manager Stop

1. Start a run as in 2a and press Home.
2. Pull down Quick Settings fully and tap the active apps button at the bottom ("1 app is active" or similar). Slackwater is listed. Tap **Stop**. Take a screenshot of the list first.
3. Watch for ten minutes. The notification is gone and the models and weeks counts stay flat. The job may stay listed as pending: if Android starts it, the app ends it at once in a fresh process, with no notification. `logs` shows any such start as "Start proc … for bound-service".
4. Open the app. Finished stations are still ready and the queue resumes.

Pass when Stop ends the run, no run resumes in the background, and opening the app resumes from the saved requests and weeks. Fail when the notification or downloads come back before the app is opened.

`scripts/canadian-device.sh task-stop` makes the same system call as the Task Manager. On the API 37 emulator, on November 30, 2026, it killed the process mid-run and left job 2403 pending, with no restart and no notification in the next minute. The handset's own Stop button is the check.

### 2d. System stop and process death

1. Start a run and press Home. Run `scripts/canadian-device.sh stop-job`, which stops the job as the system would. The notification goes and no new job starts while the app is in the background.
2. Open the app: a new run is scheduled.
3. Start a run, press Home and run `scripts/canadian-device.sh kill`. Android starts a fresh process for the job, which ends at once: `state` shows no job and no notification within seconds, and no model is written until the app is opened again.

The emulator showed the same in [background downloads](background-downloads.md). Pass when neither a system stop nor a killed process leads to a background run the person did not see start.

### 2e. Quota and battery limits

Android can defer or refuse jobs for apps in a restricted standby bucket or with background use restricted.

1. Set Settings > Apps > Slackwater > App battery usage to **Restricted**. Start a run as in 2a, press Home, and watch for ten minutes.
2. Set it back to **Optimized**. Run `adb shell am set-standby-bucket io.openwaters.slackwater.android rare` and repeat. Reset with `adb shell am set-standby-bucket io.openwaters.slackwater.android active`.

Record for each whether the job was scheduled, whether it ran, and when it ended. Pass when a refused or stopped run loses no saved work and the app resumes on the next visit. Whether Android lets the run continue is recorded, not judged. If neither setting limits the run, record that as the disposition.

### 2f. Always-on VPN

1. Install a VPN app the owner already uses, turn it on, and set it as Always-on VPN in Settings > Network > VPN. `state` shows the default network with `vpn`.
2. Start a run as in 2a and press Home.
3. With "Block connections without VPN" on, disconnect the VPN for two minutes, then reconnect.

Pass when the run continues through the VPN, waits while the VPN is down, and resumes when it comes back. The job asks for any network, so a VPN counts. Record the VPN app and whether blocking was on.

### 2g. The 30-minute no-progress stop

A run ends once nothing has been saved for `BackgroundRunMonitor.stallMillis` (30 minutes), so a station that keeps failing cannot hold the job open. Reproducing it needs IWLS requests to fail while the network stays validated.

1. In a DNS filter the phone can use as Private DNS, such as a NextDNS profile, add `api-iwls.dfo-mpo.gc.ca` to the denylist. Set the phone's Private DNS to that profile. `state` shows the Private DNS hostname and the default network as validated.
2. Clear the app's data, select All current stations, and press Home once the notification shows.
3. Log with `scripts/canadian-device.sh watch 60 | tee watch-2g.log` for 40 minutes. The notification reads "Waiting to retry…" once no station can make progress.
4. Turn Private DNS back off.

Record the time of the last saved model and the time the job and notification went away. Pass when the run ends about 30 minutes after the last saved model. If the blocked host makes downloads fail for good ("Download failed") rather than retry, the run ends sooner; record that and give the stall stop the disposition "not reproducible on a handset; covered by `BackgroundDownloadPolicyTest`".

### Android 13 and earlier

On an older handset, select a radius or All current stations and press Home. Pass when downloads pause, no notification appears, and they resume when the app is opened.

On the same handset, also open a Canadian tide station and a Canadian current gate that have never been downloaded. Pass when both show predictions. These versions lack the root certificate IWLS's chain ends at, so they connect only through the one the app carries, and no emulator test makes that connection.

## 3. Release-candidate test run

The third remaining item in #9 records the test suite against a release candidate's commit. With the handset as the only attached device, or `ANDROID_SERIAL` set to it:

```sh
rm -rf app/build/outputs/androidTest-results/connected
./gradlew :core:test :app:testDebugUnitTest :app:connectedDebugAndroidTest
python3 scripts/report-device-failures.py /dev/stdout app/build/outputs/androidTest-results
grep -rho '<skipped' app/build/outputs/androidTest-results | wc -l
```

The device suite changes the app's data, so run it after sections 1 and 2. The opt-in live IWLS checks are skipped in that run. Run them separately as their docs describe: `CanadianTidePreviewDeviceTest` with `previewPhase` in [Canadian tide previews](canadian-tide-preview.md), and `DownloadNetworkCallbackTest` with `gateHandoff=live` in [online current gates](canadian-online-gates.md). Record the handset, Android version and build from `info`, the commit, the test counts and every skipped class, and link the upstream fitter parity evidence in openwatersio/slackwater#522. Investigate any failure before marking the item done.

## What the emulator cannot stand in for

- Real cellular metering and radio handoffs, including a request that fails when its network disappears.
- The Task Manager's own Stop button, and whether Slackwater appears in its list.
- OEM battery management, which can stop jobs that stock Android keeps.
- Doze and thermal stops on real hardware.
- An always-on VPN app and Private DNS filtering.

## Recording results

Add each section's results to its evidence doc in the existing style: the date, handset, Android version, build and commit, then what happened, with times. Smoke test results go in [Canadian tide previews](canadian-tide-preview.md) and [online current gates](canadian-online-gates.md); section 2 goes in [background downloads](background-downloads.md), whose "Not yet covered" line shrinks as cases pass. Put screenshots under `docs/validation/evidence/canadian-device/`. A case that could not be reproduced gets one sentence saying why and what covers it instead. Then tick the matching item in #9.
