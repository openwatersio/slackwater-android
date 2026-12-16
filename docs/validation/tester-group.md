# Closed testing with the tester group

[Slackwater Android testers](https://groups.google.com/g/slackwater-android-testers) is the tester group for Google Play closed testing. Testers opt in to the closed track with the Google account they joined the group with, install Slackwater from Google Play, run the checks below and post the results to the group. The first assignment is the phone checks that [#9](https://github.com/openwatersio/slackwater-android/issues/9) left open, which [#17](https://github.com/openwatersio/slackwater-android/issues/17) now tracks.

This page has three parts: the group and Console setup for the owner, the post to pin in the group, and how a maintainer turns the posts into evidence.

## Setting up the group and the track

**The group.** Its About page shows these settings:

| Setting | Value | Why |
| --- | --- | --- |
| Who can join | Anyone on the web | Testers join without an invitation |
| Who can post | Group members | Testers post their own results |
| Who can view conversations | Group members | Only people who have joined read the posts. Anyone can join, so the posts are not private |
| Who can view members | Group owners | Members can't browse the member list. A post still shows its author's display name |

The group's settings, as of December 10, 2026, let new members post straight away: **Message moderation** is "No moderation" and **New member restrictions** is "No posting restriction for new members". Posts that Google marks as spam are held and the content moderators are notified, so check **Conversations > Pending** when a tester says a post didn't appear.

**The closed track.** Part 4 of the [Play Console runbook](../play-console-runbook.md#part-4-closed-testing-release-17) checks that the group is listed on the closed track's **Testers** tab and that **Countries / regions** covers where testers are. Every #9 check runs against Canadian stations, but testers need not be in Canada, so the track should cover each tester's own country.

As of December 15, 2026, the track is **Closed testing - Alpha**. Its **Testers** tab uses Google Groups and lists `slackwater-android-testers@googlegroups.com`, with `slackwater@openwaters.io` as the feedback address. It targets 178 countries and regions, including Canada and the United States, and manages that list separately from production. Release 26121000 (e732ffd), version code 26121000, was promoted from internal testing on December 10, 2026, passed Google's review, and has been available to testers since then. It is the oldest build whose results count. The release it replaced, 26112700 (0.1.0), predates the December 5 fix for Canadian downloads on Android 14 and earlier, so those downloads fail on an Android 14 phone, and it predates `scripts/check-notices.mjs`, which Part 4 requires of a candidate.

**The opt-in.** Part 5 of the runbook posts the opt-in link ([#123](https://github.com/openwatersio/slackwater-android/issues/123)). The **Testers** tab offers two links under **How testers join your test**: **Join on Android** and **Join on the web**. The web link for this app is <https://play.google.com/apps/testing/io.openwaters.slackwater.android>. Before recruiting, check it with a test account that is not opted in to internal testing, because Play serves an internal tester the internal build. Join the group, open the link signed in to Google Play with that same account, accept, and install. In Slackwater's Settings, open **About** and check that **Version** shows the candidate's version code. Then install a newer closed build over it and check that Play offers the update. Record the version codes and results on [#17](https://github.com/openwatersio/slackwater-android/issues/17).

The owner skipped this check for 26121000 on December 15, 2026. Until a tester's result gives the Slackwater version, nothing shows that the link serves that build to an account outside internal testing. The update check has not run either.

## The pinned post

This post was posted and pinned in the group on December 15, 2026. The opt-in link in it is the **Join on the web** link from the closed track's **Testers** tab. Change the pinned post and this copy together.

> **Testing Slackwater for Android: start here**
>
> Thanks for helping test Slackwater for Android. This closed test checks how the app downloads Canadian tide and current predictions to keep them offline. Downloads have to survive real networks: Wi-Fi dropping to mobile data, Data Saver, and Android stopping apps in the background.
>
> **What you need**
>
> - An Android 14 or later phone with working mobile data. Settings > About phone shows the Android version.
> - The same Google account in Google Play that you used to join this group.
> - About an hour for all six checks. Check A uses some mobile data.
> - The phone set to English, so the words on screen match the ones quoted here. If you'd rather not switch, say which language the phone uses.
>
> **Joining the test**
>
> 1. Open <https://play.google.com/apps/testing/io.openwaters.slackwater.android> on your phone, signed in to Google Play with your group account, and tap **Become a tester**.
> 2. Install Slackwater from the Play Store link on that page. It can take a few hours after you opt in for the Play Store to offer it.
> 3. Before each of checks A to E, open Settings > Apps > Slackwater > Storage and tap **Clear storage**, so the app starts with nothing downloaded. This also erases your favorites and settings in Slackwater. Skip it before F, which needs the downloads from an earlier check.
> 4. After each **Clear storage**, open Settings > Apps > Slackwater > Notifications and turn notifications on, or the download notification in C, D and E never shows. Then open Slackwater and go through the first-run tour.
>
> If you were already an internal tester, leave the internal test first, or Play keeps giving you the internal build.
>
> **The checks.** Post a result for each check you run, even a pass. A, B and C matter most.
>
> **A. Wi-Fi to mobile data.** Turn on Wi-Fi and mobile data, with Data Saver off. In Slackwater, search for Johnstone Strait - Central and open it. Tap **Download for offline use** if it shows. While it reads "Downloading", turn Wi-Fi off in Quick Settings. Pass when the download carries on over mobile data within a few seconds (it may read "Waiting for signal" briefly) and ends with a chart with no ~ marks, never "Download failed".
>
> **B. Data Saver on mobile data.** Turn Wi-Fi off and Data Saver on (Settings > Network & internet > Data Saver), and check that Slackwater is not on Data Saver's unrestricted list. Open Vancouver (Burrard Inlet) and tap **Download for offline use** if it shows. It should read "Waiting for an unrestricted network" and download nothing for two minutes. Press Home: no "Downloading" notification appears. Turn Wi-Fi back on and open Slackwater. Pass when the download finishes on Wi-Fi without tapping again. Turn Data Saver off afterwards.
>
> **C. Downloads in the background.** On Wi-Fi, scroll to the bottom of the station list and tap the **Downloads** row (a screen reader calls it "Offline downloads"). Choose **All current stations**. A "Downloading" notification appears with "Stations ready" and a progress bar. Press Home, turn the screen off, and check the notification every few minutes. Pass when the ready count keeps rising, the notification goes away on its own, and the **Downloads** row then shows every station ready. If the notification reads "Waiting to retry" or goes away with stations still left, say so and give the counts. Post a screenshot of the notification partway through.
>
> **D. Cancel from the notification.** Start C again, press Home, and tap **Cancel** on the notification. Wait five minutes without opening Slackwater: the notification should stay gone. Then open Slackwater. Pass when nothing restarts until you open the app, and opening it carries on with the stations that were left.
>
> **E. Stop from the active apps list.** Start C again and press Home. Pull Quick Settings fully down and tap the active apps button at the bottom ("1 app is active" or similar). Take a screenshot, then tap **Stop** next to Slackwater. Wait ten minutes without opening Slackwater: the notification should stay gone. Then open Slackwater. Pass when nothing restarts until you open the app, and stations that were ready are still ready.
>
> **F. Offline.** After any check that finished, and without clearing storage, turn on airplane mode, check that Wi-Fi is off too, swipe Slackwater away from Recents and open the stations you downloaded. Pass when each shows its chart with no download button.
>
> If you can build Android apps from source and want to go further, the [full device runbook](https://github.com/openwatersio/slackwater-android/blob/main/docs/validation/canadian-device-runbook.md) covers interruptions, restarts, battery limits, VPNs and more. It needs a debug build, which replaces the Play install and its data.
>
> **Posting a result.** Start a new conversation in the group for each session, and copy this template:
>
> ```
> Check: A / B / C / D / E / F
> Result: pass / fail / blocked
> Phone: maker and model
> Android version:
> Slackwater version: (in Slackwater, Settings > About, under Version, such as 0.1.0 (26121000))
> Phone language:
> Network: Wi-Fi, mobile data (carrier), Data Saver on or off, VPN
> Date and time, with time zone:
> What you did:
> What happened: (what the screen read, and roughly when)
> Screenshots:
> ```
>
> "Blocked" means you couldn't run the check, such as no mobile data or no active apps button. Say why.
>
> A maintainer summarizes results on the project's public GitHub page: the phone model, Android version, what happened, and sometimes a screenshot, never your name or address. Crop screenshots to Slackwater's own notification or row, and leave out your phone number, location and anything else personal.

## Turning results into evidence

The maintainer for closed testing, Bryan Clark ([clarkbw](https://github.com/clarkbw)), summarizes the group's results in [#17](https://github.com/openwatersio/slackwater-android/issues/17) about once a week, and when a check first passes or fails. Each summary lists, for each check, the phones and Android versions that passed, failed or were blocked, and names the checks and conditions nobody has covered yet. Failures become issues with the tester's steps. The maintainer copies the results that hold up into the evidence docs in the style [the device runbook](canadian-device-runbook.md#recording-results) describes, marked as tester reports from a Play build, with the version code in place of the commit. Summaries, issues and evidence leave out testers' names and addresses, and a screenshot is cropped to Slackwater's own notification or row before it is copied. Results from a build older than the recorded candidate don't count.

A tester's result is a Play-distributed release build seen from the screen. It settles what the person sees: whether a download continues, pauses, resumes or stops, and whether a notification comes back. It does not show which weeks were saved or when, because `run-as` cannot read a release build's files. Where #9 needs that, such as "weeks saved before the interruption keep their old write times", the debug-build steps in the [device runbook](canadian-device-runbook.md) still have to run once on an Android 14 or later phone.

| Check | #9 item and runbook section |
| --- | --- |
| A | First item, network loss: runbook 1f |
| B | First item, Data Saver on a metered connection: runbook 1g |
| C | Second item, progress: runbook 2a |
| D | Second item, notification Cancel: runbook 2b |
| E | Second item, Task Manager Stop: runbook 2c |
| F | First item, offline reuse: runbook 1d |
