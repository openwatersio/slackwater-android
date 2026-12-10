# Closed testing with the tester group

[Slackwater Android testers](https://groups.google.com/g/slackwater-android-testers) is the tester group for Google Play closed testing. Testers opt in to the closed track with the Google account they joined the group with, install Slackwater from Google Play, run the checks below and post the results to the group. The first assignment is the phone checks that [#9](https://github.com/openwatersio/slackwater-android/issues/9) still needs.

This page has three parts: the group and Console setup for the owner, the post to pin in the group, and how a maintainer turns the posts into evidence.

## Setting up the group and the track

**The group.** Its About page shows these settings:

| Setting | Value | Why |
| --- | --- | --- |
| Who can join | Anyone on the web | Testers join without an invitation |
| Who can post | Group members | Testers post their own results |
| Who can view conversations | Group members | Results and device details stay inside the group |
| Who can view members | Group owners | Testers' addresses stay private |

In the group's settings, also check that new members can post without approval, or that someone approves posts within a day.

**The closed track.** Part 4 of the [Play Console runbook](../play-console-runbook.md#part-4-closed-testing-release-17) checks that the group is listed on the closed track's **Testers** tab and that **Countries / regions** covers where testers are. Every #9 check runs against Canadian stations, but testers need not be in Canada, so the track should cover each tester's own country.

**The opt-in.** Part 5 of the runbook posts the opt-in link once the first closed build is in review ([#123](https://github.com/openwatersio/slackwater-android/issues/123)). Before recruiting, check it with a test account: join the group, open the link signed in to Google Play with that same account, accept, and install. Then install a newer closed build over it and check that Play offers the update. Record the version codes and results on [#17](https://github.com/openwatersio/slackwater-android/issues/17).

## The pinned post

Pin this post in the group once the opt-in link works. Replace `<opt-in link>` with the link from the closed track's **Testers** tab.

> **Testing Slackwater for Android: start here**
>
> Thanks for helping test Slackwater for Android. This closed test checks how the app downloads Canadian tide and current predictions to keep them offline. Downloads have to survive real networks: Wi-Fi dropping to mobile data, Data Saver, and Android stopping apps in the background.
>
> **What you need**
>
> - An Android 14 or later phone with working mobile data. Settings > About phone shows the Android version.
> - The same Google account in Google Play that you used to join this group.
> - About half an hour. Check A uses some mobile data.
>
> **Joining the test**
>
> 1. Open <opt-in link> on your phone, signed in to Google Play with your group account, and tap **Become a tester**.
> 2. Install Slackwater from the Play Store link on that page. It can take a few hours after you opt in for the Play Store to offer it.
> 3. Before each check below, open Settings > Apps > Slackwater > Storage and tap **Clear storage**, so the app starts with nothing downloaded.
>
> **The checks.** Post a result for each check you run, even a pass. A, B and C matter most.
>
> **A. Wi-Fi to mobile data.** Turn on Wi-Fi and mobile data. In Slackwater, search for Johnstone Strait - Central and open it. Tap **Download for offline use** if it shows. While it reads "Downloading", turn Wi-Fi off in Quick Settings. Pass when the download carries on over mobile data within a few seconds (it may read "Waiting for signal" briefly) and ends with a chart with no ~ marks, never "Download failed".
>
> **B. Data Saver on mobile data.** Turn Wi-Fi off and Data Saver on (Settings > Network & internet > Data Saver), and check that Slackwater is not on Data Saver's unrestricted list. Open Vancouver (Burrard Inlet) and tap **Download for offline use**. It should read "Waiting for an unrestricted network" and download nothing for two minutes. Press Home: no "Downloading" notification appears. Turn Wi-Fi back on and open Slackwater. Pass when the download finishes on Wi-Fi without tapping again. Turn Data Saver off afterwards.
>
> **C. Downloads in the background.** On Wi-Fi, scroll to the bottom of the station list and tap **Offline downloads**. Choose **All current stations**. A "Downloading" notification appears with "Stations ready" and a progress bar. Press Home, turn the screen off, and check the notification every few minutes. Pass when the ready count keeps rising and the notification goes away on its own when it finishes. Post a screenshot of the notification partway through.
>
> **D. Cancel from the notification.** Start C again, press Home, and tap **Cancel** on the notification. Wait five minutes without opening Slackwater: the notification should stay gone. Then open Slackwater. Pass when nothing restarts until you open the app, and opening it carries on with the stations that were left.
>
> **E. Stop from the active apps list.** Start C again and press Home. Pull Quick Settings fully down and tap the active apps button at the bottom ("1 app is active" or similar). Take a screenshot, then tap **Stop** next to Slackwater. Wait ten minutes without opening Slackwater: the notification should stay gone. Then open Slackwater. Pass when nothing restarts until you open the app, and stations that were ready are still ready.
>
> **F. Offline.** After any check that finished, turn on airplane mode, swipe Slackwater away from Recents and open the stations you downloaded. Pass when each shows its chart with no download button.
>
> If you have a computer with adb and want to go further, the [full device runbook](https://github.com/openwatersio/slackwater-android/blob/main/docs/validation/canadian-device-runbook.md) covers interruptions, restarts, battery limits, VPNs and more.
>
> **Posting a result.** Start a new conversation in the group for each session, and copy this template:
>
> ```
> Check: A / B / C / D / E / F
> Result: pass / fail / blocked
> Phone: maker and model
> Android version:
> Slackwater version: (Settings > Apps > Slackwater, at the bottom)
> Network: Wi-Fi, mobile data (carrier), Data Saver on or off, VPN
> Date and time, with time zone:
> What you did:
> What happened: (what the screen read, and roughly when)
> Screenshots:
> ```
>
> "Blocked" means you couldn't run the check, such as no mobile data or no active apps button. Say why. Please leave out your phone number, location and anything else personal.

## Turning results into evidence

The maintainer for closed testing summarizes the group's results in [#9](https://github.com/openwatersio/slackwater-android/issues/9) about once a week, and when a check first passes or fails. Each summary lists, for each check, the phones and Android versions that passed, failed or were blocked, with links to the group posts, and names the checks and conditions nobody has covered yet. Failures become issues with the tester's steps. The maintainer copies the results that hold up into the evidence docs as [the device runbook](canadian-device-runbook.md#recording-results) describes, marked as tester reports from a Play build.

A tester's result is a Play-distributed release build seen from the screen. It settles what the person sees: whether a download continues, pauses, resumes or stops, and whether a notification comes back. It does not show which weeks were saved or when, because `run-as` cannot read a release build's files. Where #9 needs that, such as "weeks saved before the interruption keep their old write times", the debug-build steps in the [device runbook](canadian-device-runbook.md) still have to run once on an Android 14 or later phone.

| Check | #9 item and runbook section |
| --- | --- |
| A | First item, network loss: runbook 1f |
| B | First item, Data Saver on a metered connection: runbook 1g |
| C | Second item, progress: runbook 2a |
| D | Second item, notification Cancel: runbook 2b |
| E | Second item, Task Manager Stop: runbook 2c |
| F | First item, offline reuse: runbook 1d |
