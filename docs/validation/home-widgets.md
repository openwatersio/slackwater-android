# Home-screen station widgets

## Pixel Launcher

On the Android API 37 emulator, add Slackwater from the Pixel Launcher widget picker. Search for Friday Harbor and select the **San Juan Island · Tides · noaa/9449880** result. The two-column card shows the station, tide height and arrow, next turn, curve and snapshot time. Drag its right handle to four columns. The name and reading now share a row, the reading includes the tide direction, and the curve uses the wider time span.

With both emulator radios off and the app process absent, the launcher retained the wide card with its snapshot time. Tapping it delivered `slackwater://station/noaa%2F9449880` to the main activity and opened the Friday Harbor tide timeline. Restore Wi-Fi and cellular data after the check.

### Sky at the snapshot time

At 250 dp wide, check that the icons share the station name’s half of the header. The reading keeps the other half when both icons appear.

These API 37 Pixel Launcher captures predate the header, label contrast and moon outline changes. They show the same minute at Friday Harbor, Washington (8:38 PM PST), and Apra Harbor, Guam (2:38 PM the next day). The small card shows daylight in Guam. Drag its right edge to four columns to see the sun and the waxing moon. Only the moon is up at Friday Harbor.

| Small Apra Harbor card | Wide Apra Harbor card |
| --- | --- |
| ![Friday Harbor at night above a small daylight card for Apra Harbor](widget-small.png) | ![Wide cards with the moon at Friday Harbor and both sun and moon at Apra Harbor](widget-wide.png) |

With Premium, turn Sky off in Settings. Without Premium, you can restore Sky but cannot turn it off. Both cards should refresh and keep their gradients while the sun and moon disappear. The sky follows the printed snapshot time even if Android delays the next refresh. On API 26–30 the bitmap supplies the rounded corners. API 31 and later clip the gradient to the card outline.

`WidgetRenderingTest.fridayHarborSkyFollowsTheStampedInstantAtBothSizes` checks daylight, twilight and night at fixed times, including the darkening at the bottom of the card and the lit side of the moon.

## Coverage and refresh

An online current station needs a saved uninterrupted prediction covering the requested widget span. A current fit must pass the same recipe and fit-window checks used in the app. The rendering tests use an expired Arran Rapids window and compatible and incompatible Johnstone Strait fits. Settings tests exercise station successors and selection by tide or current.

“Nearest” uses the last station IDs found under the current location permission from the app’s foreground fix or a usable last-known system fix read during configuration. The widget never requests background location. WorkManager schedules periodic refresh and can defer it. Each card shows its snapshot time except for a Canadian live measurement, which shows the measurement time. With Premium, check Seattle for a white estimate at the current time and Victoria for a white marker at the measured height and time after downloading a fresh fit. Check both widths, switch to free access and verify that only predictions remain. See the [widget contract](../ios-parity.md) for request and expiry timing. A measured current window can show its observed closing as a station-local time. Otherwise the caption names the next event: a high or low, or for a current a slack where the water is truly slack, or a maximum or same-direction minimum with its speed once a later sample confirms the turn ("Minimum flood 0.7 kn", "~" from an approximate model). The wording is the iOS accessory widget's; the iOS home-screen widgets show no such line. `WidgetRenderingTest.aCurrentCaptionNamesItsNextEventOfAnyKind` covers the current labels.

## Saved stations and model replacement

On the API 37 emulator, Friday Harbor showed the filled favorite star before and after a force-stop. Opening its station link cold started a new app process (PID 25270 to 25495), and the favorite action still read “Remove from favorites.”

To repeat the favorite check, open Friday Harbor and add it to Favorites. Record the PID with `adb shell pidof io.openwaters.slackwater.android`, then run:

```sh
adb shell am force-stop io.openwaters.slackwater.android
adb shell am start -W -a android.intent.action.VIEW -d https://slackwater.xyz/tides/friday-harbor io.openwaters.slackwater.android
adb shell pidof io.openwaters.slackwater.android
```

Confirm the PID changed and the station still offers “Remove from favorites.” Restore its original favorite state afterward.

The device test `WidgetRenderingTest.widgetReadsCompleteFitOnBothSidesOfAtomicReplacement` renders Johnstone Strait Central through the widget’s AndroidPredictionRepository and RemoteViews using an isolated model directory. It pauses the writer after syncing a replacement current fit to a temporary file. The displayed speed matches the original fit while the new fit is staged and matches the replacement fit after publication. The curve is visible at both reads.
