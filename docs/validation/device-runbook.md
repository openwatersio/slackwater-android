# Physical-device runbook for issue #27

This runbook covers the items in [#27](https://github.com/openwatersio/slackwater-android/issues/27) that still need a handset. Each section says which device it needs, how to set it up, what to do and watch, what to record, and the pass rule. The pass rules come from the iOS contract pinned in the [parity ledger](../ios-parity.md) and from the device rows of the [accessibility matrix](accessibility.md). Results go back into [android-performance.md](android-performance.md) and [accessibility.md](accessibility.md), with raw files under `evidence/device/`.

The whole runbook fits in one sitting of about three hours: one hour of performance runs while the phone sits on the desk, then the hands-on checks. Do the foldable checks on the foldable and the rest on whichever phone you use for the performance baselines. A foldable can serve as both.

## What you need

- A dedicated, unlocked phone on Android 14 (API 34) or later, charging over USB, with developer options and USB debugging on. Macrobenchmark refuses to run below 25% battery unless charging.
- For scenario 38, a foldable with a hinge angle sensor. `scripts/device-run.sh conditions` reports whether the sensor is present.
- A USB or Bluetooth hardware keyboard, and headphones for the TalkBack pass.
- On the computer: `adb`, Node, and a video player that steps one frame at a time and shows the timestamp, such as `mpv` (`.` steps forward, `,` back; `--osd-level=3` shows the time). `ffprobe` from ffmpeg is optional.
- The worktree at the commit under test, with `node scripts/sync-upstream.mjs` already run.

Set the serial once per shell. Every command below and every `scripts/device-run.sh` subcommand uses it.

```sh
adb devices -l
export ANDROID_SERIAL=SERIAL   # the phone's serial from the list above
out=docs/validation/evidence/device/$(adb shell getprop ro.product.model | tr -d '\r ')
mkdir -p "$out"/manual "$out"/fold "$out"/keyboard "$out"/talkback "$out"/colour "$out"/dst "$out"/slack-caps
scripts/device-run.sh conditions
```

`scripts/device-run.sh conditions` prints a Markdown table of the device, OS build, display, refresh rate, hinge sensor, battery, thermal state, network, locale, font scale, animation scale, RTL, colour correction, TalkBack version, installed builds and Git commit. Paste it above every result you record. `scripts/device-run.sh reset` restores font scale 1.0, animations, left-to-right layout, normal colour, Data Saver off and the network on.

Two builds are used:

| Build | Package | Install | Used for |
|---|---|---|---|
| Benchmark (R8, debug-signed, not debuggable) | `io.openwaters.slackwater.android.benchmark` | `scripts/device-run.sh install-benchmark` | All timings |
| Debug | `io.openwaters.slackwater.android` | `scripts/device-run.sh install-debug` | Accessibility, fold, DST and visual checks |

`install-benchmark` prints the SHA-256 of both APKs; record them with the timings.

## What the emulator cannot stand in for

- **Timings.** Emulator runs verified the harness only. Budgets come from the handset.
- **The hinge.** `DetailHinge` reads `Sensor.TYPE_HINGE_ANGLE`, which the API 37 phone emulator lacks. `DetailPostureTest` resizes a Compose layout, which covers schedule restoration but not the hinge-driven slide back to the saved moment.
- **Hearing TalkBack.** Emulator runs read the speech captions. Pronunciation, pauses and whether a reading makes sense heard aloud need a listener.
- **A physical keyboard.** The emulator tests inject key events. Focus rings, key repeat and the keyboard's own navigation keys need real hardware.
- **Real network and chart packs.** Offline map timings depend on the device's storage and the downloaded packs.
- **Panel contrast.** Screenshots measure the pixels the app draws. Viewing on a real panel in daylight is a separate, informal check.

## Before a phone arrives

An emulator can rehearse some sections now, so the handset sitting only confirms them. Results from an emulator go in the evidence docs marked as emulator runs; they don't tick #27.

- **Can run now:** section 4's greyscale captures and contrast ratios, which measure the app's own pixels; section 5's DST crossing, including the sun times against NOAA; section 6's slack caps screenshots; and section 3.1's key sequences and focus orders, typed on the computer's keyboard into the emulator window. For section 2, a foldable AVD may report a hinge angle sensor; if `scripts/device-run.sh conditions` says "present", cases D to I can be rehearsed.
- **Must wait for a phone:** every timing in section 1, the TalkBack listening in section 3.2, the focus ring and key repeat on a real keyboard, and the hinge slide in section 2's cases A to C.

## 1. Performance baselines

**Device:** the dedicated phone. **Build:** benchmark. **Pass rule:** none yet. This item sets the Android regression budgets from the spread of repeated runs on the same handset (iOS `performance.md`: profile an optimized build on a physical device, state the boundary, separate cold from warm). Do not copy iOS timings into the budget.

### 1.1 Prepare the returning-user state

Follow [Physical-device run](android-performance.md#physical-device-run): English UI, airplane mode on, the Friday Harbor row visible on the list and the series filter on All.

```sh
scripts/device-run.sh install-benchmark
adb shell pm clear io.openwaters.slackwater.android.benchmark
scripts/device-run.sh network offline
adb shell monkey -p io.openwaters.slackwater.android.benchmark -c android.intent.category.LAUNCHER 1
```

On the phone: deny location, step through the tour at Friday Harbor, return to the list and check that Friday Harbor shows as a row. Leave the phone face up, with the screen timeout set to 30 minutes or more, and don't touch it during a run.

### 1.2 Run the harness three times

Each `benchmark` call runs five iterations per journey and saves the results JSON, the Perfetto traces, the instrumentation output and the conditions before and after in a new timestamped folder. Run the whole set three times. Between sets, let the phone cool to thermal status 0 (shown by `conditions`) and keep everything else the same.

```sh
for set in 1 2 3; do
  scripts/device-run.sh benchmark io.openwaters.slackwater.benchmark.StationBenchmark "$out/station"
  scripts/device-run.sh benchmark io.openwaters.slackwater.benchmark.DetailBenchmark "$out/detail"
  scripts/device-run.sh benchmark io.openwaters.slackwater.benchmark.ScrubBenchmark "$out/long-scroll"
  scripts/device-run.sh benchmark io.openwaters.slackwater.benchmark.MapBenchmark "$out/map-calculation"
done
```

| Harness | Journeys | Boundary |
|---|---|---|
| `StationBenchmark` | Cold and warm list, focus search, first and repeat search, first and repeat named prediction | [Station benchmarks](android-performance.md) |
| `DetailBenchmark` | Tide (Friday Harbor), measured current (Flat Point) and unavailable (Aigio), each cold and warm | [Bundled station detail](android-performance.md#bundled-station-detail) |
| `ScrubBenchmark` | Six swipes forward and six back across days on Friday Harbor | [Multi-day chart](android-performance.md#multi-day-chart-scrubbing): frames and memory, not elapsed time |
| `MapBenchmark` | Pin calculation for three cameras, excluding drawing | [Map calculations](map-performance.md) |

The detail and long-scroll journeys record a Friday Harbor visit, so run `StationBenchmark` first in each set as the loop does. If a journey fails, its folder keeps `instrument.txt`; fix the state and rerun that class in the same set. Record any failure with the set it happened in. On the emulator, `DetailBenchmark#warmUnavailableDetail` once timed out waiting for "Predictions unavailable" on its fourth iteration.

Turn the results into a table and proposed budgets:

```sh
node scripts/benchmark-spread.mjs "$out"/station/*/*-benchmarkData.json
node scripts/benchmark-spread.mjs "$out"/detail/*/*-benchmarkData.json
node scripts/benchmark-spread.mjs "$out"/long-scroll/*/*-benchmarkData.json --metric frameOverrunMsP95 --metric memoryRssAnonMaxKb
node scripts/benchmark-spread.mjs "$out"/map-calculation/*/*-benchmarkData.json
```

The script refuses runs from different device fingerprints and needs at least three runs before it proposes a budget. Durations and memory give five samples per run. Frame metrics pool every frame of a run, so the script reports each run's percentile under names such as `frameOverrunMsP95` and `frameDurationCpuMsP50`.

### 1.3 Setting the budgets

For each journey and metric, take the median of each independent run. The proposed budget is the slowest run median plus the spread of the run medians (slowest minus fastest), and never less than 10% above the slowest run median. A later run on the same handset, build type and conditions whose median exceeds the budget is a regression to investigate, not an automatic failure: rerun once, then compare traces. Record the budget with the device, OS build, app commit and APK SHA-256 it came from; a new handset or OS update needs new runs.

For the long scroll, set the budget on frame overrun P95 and the anonymous RSS maximum, not on the elapsed time, which is mostly gesture injection. Both built-in figures span the whole iteration, including launch. To read the named interval's own frames and memory, open an iteration's `.perfetto-trace` in [ui.perfetto.dev](https://ui.perfetto.dev), find the `scrubAcrossDays` slice in the instrumentation process and follow the method in [android-performance.md](android-performance.md#multi-day-chart-scrubbing).

### 1.4 Detail capabilities without a harness

`DetailBenchmark` covers a tide, a measured current and an unavailable station. A derived gate, an online gate and a fitted Canadian tide have no Macrobenchmark journey yet. Time them by hand with the boundary from iOS `performance.md`, "first complete detail frame", which here means the station name and the chart's reading are both drawn.

| Capability | Link | Before measuring |
|---|---|---|
| Derived gate | `https://slackwater.xyz/currents/malibu-rapids` | Open once online so its reference-port fit downloads |
| Online gate | `https://slackwater.xyz/currents/arran-rapids` | Open once online and wait for the week to download |
| Fitted Canadian tide | `slackwater://station/chs-vancouver` | Open once online and wait for the fit to finish |

For each, five cold and five warm launches with airplane mode on after the downloads:

```sh
pkg=io.openwaters.slackwater.android.benchmark
link=https://slackwater.xyz/currents/malibu-rapids
adb shell settings put system show_touches 1
# Cold: stop the process first. Warm: press Home instead and keep the process.
adb shell am force-stop $pkg
adb shell screenrecord --time-limit 10 /sdcard/detail.mp4 &
sleep 1
adb shell am start -W -a android.intent.action.VIEW -d "$link" $pkg
wait
adb pull /sdcard/detail.mp4 "$out/manual/malibu-cold-1.mp4"
```

`am start -W` prints `TotalTime`, the time from the launch request to the app's first frame (Android's time to initial display); record it. In the video, find the first frame in which the app's window appears and the first frame that shows both the station name and the reading under the chart. Launch to reading is `TotalTime` plus the gap between those two timestamps, at one-frame resolution. These hand timings are not comparable with the Macrobenchmark numbers; keep them in their own table.

### 1.5 The interactive map, offline and online

No harness measures the map screen itself; `MapBenchmark` times the pin calculation alone. The iOS boundary is "map-button tap to a visible, interactive map with its initial pin state", separating the first presentation from later ones, and recording whether the run is offline and whether chart packs are present. Measure it from a screen recording with touches shown.

Run four states, five cold and five warm each:

| State | Setup |
|---|---|
| Online, no packs | `adb shell pm clear` the benchmark app, prepare as in 1.1 with the network on, then open the list footer's **Downloads** and **Remove chart packs** if any are listed |
| Online, packs ready | In **Downloads**, wait until **Offline chart** reads "N of N areas ready" |
| Offline, packs ready | The previous state, then `scripts/device-run.sh network offline` |
| Offline, no packs | Remove the packs online, then go offline. Expect "Basemap unavailable" or "Use local pins"; record which |

Steps for one sample:

1. Cold: `adb shell am force-stop io.openwaters.slackwater.android.benchmark`, open the app from the launcher and wait for the list. Warm: open the map, return with **List**, and wait two seconds.
2. `adb shell screenrecord --time-limit 15 /sdcard/map.mp4 &`
3. Tap **Map**. As soon as pins appear, tap the nearest standalone tide pin.
4. `adb pull /sdcard/map.mp4 "$out/manual/map-<state>-<cold|warm>-<n>.mp4"`

From the video record three times: the frame where the touch dot first shows on **Map**; the first frame with the basemap and the pins drawn; and, from the touch dot on the pin to the first frame of its preview card, the first responsive station selection. `ffprobe -v error -select_streams v -show_entries frame=pts_time -of csv=p=0 map.mp4` lists every frame's timestamp if your player does not show it. Report median and range per state.

## 2. Foldable posture, scenario 38

**Device:** a foldable with a hinge angle sensor, Android 11 or later. **Build:** debug. **Pass rule:** scenario 38 and §8 of the [timeline spec][spec] at `96567d8`: unfolding after moving the chart lands on the folded instant, including one weeks from now; folding while at now lands on refreshed now. Both directions keep the chosen schedule week. A schedule in the upper half of the viewport returns to view after its data loads; a glimpse at the bottom leaves the chart in view; scrolling while data loads cancels the pending restoration. While the hinge opens, the strip starts up to six hours past the saved moment and slides back in step with the hinge, landing exactly on it when flat or when the hinge rests for 0.25 s. Closing to the cover screen, or animations off, lands directly. `DetailPostureTest` and `DetailHingeTest` cover the layout and timing logic; this pass covers the sensor.

Setup:

```sh
scripts/device-run.sh install-debug
scripts/device-run.sh reset
scripts/device-run.sh conditions          # Hinge angle sensor must read "present"
adb shell cmd device_state print-state    # record before each fold or unfold
```

Open Friday Harbor at now on the cover screen with `adb shell am start -a android.intent.action.VIEW -d https://slackwater.xyz/tides/friday-harbor io.openwaters.slackwater.android`. Before each case, write down the lead's date and time, the schedule week, and what is at the top of the viewport. Afterwards, write down the same three and take a screenshot with `adb exec-out screencap -p > "$out/fold/<case>.png"`. Film each unfold with a second phone: `screenrecord` follows one display and may stop when the active display changes.

| Case | Steps | Pass |
|---|---|---|
| A. Unfold, moved a day | Folded. Slide the chart about a day forward and let it rest. Unfold slowly over two or three seconds. | The strip appears ahead of the saved moment and slides back as the hinge opens. It lands on the noted instant at flat. Week unchanged. |
| B. Unfold, weeks away | Folded. Tap the date in the day row, pick a date three weeks ahead, let it land. Unfold. | Lands on that instant, three weeks out, with data on both sides. Week unchanged. |
| C. Unfold, paused hinge | Repeat A, stopping the hinge halfway for a second. | The slide stops with the hinge and lands on the instant about 0.25 s after the hinge rests. |
| D. Fold, at now | Unfolded, at now (no Now pill). Wait a minute. Fold to the cover screen. | Lands directly on refreshed now; no Now pill. Week unchanged. |
| E. Fold, moved | Unfolded. Slide a day forward. Fold. | Lands directly on the noted instant. |
| F. Schedule in upper half | Folded. Scroll down until the schedule's heading is in the upper half of the screen. Unfold. | After the rows load, the page scrolls so the schedule is in view. |
| G. Glimpse at the bottom | Folded. Scroll so only the top of the schedule shows at the bottom of the screen. Unfold. | The chart stays in view. |
| H. Scroll while loading | Do F, and scroll the page while the rows are still loading after the unfold. | The page stays where you scrolled it. |
| I. Animations off | `scripts/device-run.sh animations off`, then repeat A. Restore with `animations on`. | Lands directly on the instant, with no slide. |

Record for each case: the conditions table, `print-state` before and after, the noted and observed instant, week and top content, the screenshot, and the video for A to C. A case fails if the instant changes, the week changes, or the page lands somewhere other than the table says.

## 3. Keyboard, RTL order and a TalkBack listening pass

**Device:** any phone with a hardware keyboard paired; repeat the keyboard part on the foldable unfolded if time allows. **Build:** debug. **Pass rules:** §15 and scenario 23 of the [timeline spec][spec] at `96567d8`, and the [device checks](accessibility.md#device-checks). Left and Right move the timeline five minutes earlier and later in every text direction, because the timeline reads left to right in time. Each step speaks the lead state, value and unit when known, the set on a measured current, then the station-local date, time and zone, with no `~`. Next and previous event park exactly on an event. Commentary and Now are ordinary buttons with full spoken labels ("High tide in 28 minutes", "Return to now").

### 3.1 Keyboard chronology, LTR then RTL

```sh
scripts/device-run.sh install-debug
scripts/device-run.sh reset
open() { adb shell am start -a android.intent.action.VIEW -d "$1" io.openwaters.slackwater.android; }
open https://slackwater.xyz/tides/friday-harbor/2026-10-31T23:50-07:00
```

1. Press Tab until the focus ring surrounds the chart. Write down every stop on the way, in order.
2. Press Right three times. The lead moves to 11:55 PM, then 12:00 AM on Nov 1, then 12:05 AM. Press Left three times to return to Oct 31, 11:50 PM PDT.
3. `open https://slackwater.xyz/tides/friday-harbor/2026-11-01T01:50-07:00`, focus the chart, and press Right twice: 1:55 AM PDT, then 1:00 AM PST (the repeated hour). Press Left twice to come back to 1:50 AM PDT.
4. `open https://slackwater.xyz/tides/friday-harbor/2027-03-14T01:50-08:00`, focus the chart, press Right twice: 1:55 AM PST, then 3:00 AM PDT. Left twice returns to 1:50 AM PST.
5. Keep tabbing from the chart through commentary, Now, the schedule's day rows and dated events, Station details and Nearby. Write down the order. Press Enter on a dated event: the chart selects that instant. Open a sheet with Enter (Range or Moon), close it with Escape or Back, and record where focus returns.
6. From the list, Tab to Search, Enter, type "port", Escape, Back: focus returns to Search (already covered on the emulator; confirm on hardware).

Then `scripts/device-run.sh rtl on`, reopen each link and repeat 1 to 5. The layout mirrors, the Tab order follows the mirrored reading order, and Right still advances time. `scripts/device-run.sh rtl off` afterwards. Force RTL mirrors the layout with English text; no shipped locale is right-to-left, so this stands in for one.

Record: the two focus orders as numbered lists, before and after lead readings for each key press, the Enter and Escape results, and a screenshot of the focus ring in each direction. Fail if a key moves time the wrong way, skips or repeats a time, shows the wrong zone, or focus lands somewhere other than the control that opened a sheet.

### 3.2 TalkBack listening pass

```sh
scripts/device-run.sh talkback on
```

In TalkBack settings, turn on **Display speech output** so captions back up what you hear. Wear headphones, speech rate at default. Swipe right through each screen below, one element at a time, then swipe left back to the start. Write down what you hear, word for word, and screenshot the caption whenever it differs from what you heard or reads badly aloud.

| Screen | Traverse | Listen for |
|---|---|---|
| Station list | My Location, Favorites, Near Me, Recents, footer. Then use heading navigation through the four headings. | Headings in written case, not capitals. Each card is one stop. Headings navigation stops on nothing inside a card. |
| Friday Harbor detail | Header, chart, commentary, Now, Range, Moon, schedule, footer. Swipe up and down on the chart to adjust; open Actions for Next event and Previous event. | One reading per chart stop, in the order above. Five-minute steps. Each event row speaks its type, date, time and value, and activating it selects that instant. |
| Flat Point (measured current) | As above, at a slack and at a maximum. | "Slack" only at the zero instant; speed and set where shown; no "~". |
| Malibu Rapids (derived gate) | The chart and schedule. | No speed or bearing is spoken. Slacks are named. Nothing claims a value it lacks. |
| Arran Rapids (online gate) | The chart if downloaded, otherwise the notice card. | The notice is read in full; the "Try … instead" link is reachable. |

Record: the transcript per screen, the TalkBack version from `conditions`, and screenshots of any mismatch. Fail if traversal order differs from the visual order, a control is silent or speaks a raw identifier, a reading omits its date or zone, or a derived or unknown value is spoken as if known. Turn TalkBack off with `scripts/device-run.sh talkback off`, or with the volume-key shortcut if you can no longer reach the terminal.

## 4. Reduced motion, contrast and colour-independent meaning

**Device:** the phone. **Build:** debug. **Pass rules:** §15 and scenarios 11 and 25 of the [timeline spec][spec], detail scenario 30, and the contrast floors in [accessibility.md](accessibility.md): 4.5:1 for normal text, 3:1 for large text and essential graphics.

Reduced motion:

```sh
scripts/device-run.sh animations off
```

On Friday Harbor: tap a later day in the schedule, tap an event row, tap the plot near a high tide, slide the chart and release within ten minutes of a high, pick a date, and replay the tour from Settings. Each must land at once, with no travel, and focus stays on the control you used. Record a screen recording of the sequence. `scripts/device-run.sh animations on` afterwards.

Greyscale and contrast:

```sh
scripts/device-run.sh greyscale on
adb exec-out screencap -p > "$out/colour/<screen>.png"
```

Capture the online gate (Arran Rapids), the derived gate (Malibu Rapids), the unavailable station (Aigio), a Canadian current with a provisional "~" value, the map with pins, Settings and the Downloads sheet. In each greyscale capture, high and low, current direction, slack, magnitude and the derived gate's unknown must still be told apart by glyph, text or shape. Then turn greyscale off, capture the same screens in colour, and measure text and essential graphics against their ground with a contrast checker sampling the screenshot. Record each ratio next to its screen. Ratios below the floor that accessibility.md already lists as following iOS (the coloured set and provisional inks) are recorded, not failed.

## 5. Crossing daylight saving time

**Device:** the phone. **Build:** debug. **Pass rules:** scenarios 14 and 27 of the [timeline spec][spec] at `96567d8`. On a transition week the civil day spans 23 or 25 hours at the same scale; sunrise, sunset and noon stay correct locally. Moving several weeks either way across a transition shows no sample gap, duplicate event, broken night band or jump in the selected instant, and the left edge does not change while the chart is moving. `TimelineChunksTest` covers the seams in the timeline layer; this pass covers what is drawn.

```sh
scripts/device-run.sh install-debug
adb shell settings put system show_touches 1
adb shell screenrecord --time-limit 120 /sdcard/dst-spring.mp4 &
adb shell am start -a android.intent.action.VIEW \
  -d https://slackwater.xyz/tides/friday-harbor/2027-03-12T12:00-08:00 io.openwaters.slackwater.android
```

1. Slide the chart slowly forward through March 13, 14 and 15, then fling forward two weeks and back to March 12. Stop on March 14.
2. On March 14, use the keyboard or TalkBack's adjust action to step from the night band's end to its start; note the sunrise and sunset times the chart shows for March 13 and 14 and the solar noon if shown.
3. Compare them with [NOAA's solar calculator](https://gml.noaa.gov/grad/solcalc/) for Friday Harbor (48.546° N, 123.013° W). Sunrise and sunset on March 14 fall about an hour later on the clock than on March 13.
4. Watch the night bands either side of the transition: each runs unbroken from sunset to sunrise. The schedule shows seven local days with no repeated or missing high or low.
5. While a fling is still moving, watch the left side of the strip: no jump while moving; any change waits for rest. The selected instant never jumps when the chart comes to rest.
6. Stop the recording if it is still running (`adb shell pkill -INT screenrecord`) and `adb pull /sdcard/dst-spring.mp4 "$out/dst/"`.
7. Repeat with `https://slackwater.xyz/tides/friday-harbor/2026-10-30T12:00-07:00` across November 1, 2026, the 25-hour day, as `dst-fall.mp4`.

Record: both videos, screenshots at rest on the transition day and the days either side, the sun times beside NOAA's, and the schedule rows for the transition week. Fail on any gap, duplicate, broken night band, a sun time more than a minute or two off NOAA's, or a jump of the selected instant.

## 6. Slack caps on a real current

**Device:** the phone. **Build:** debug. **Pass rule:** scenario 36 of the [timeline spec][spec]. Window and green runs replace the curve, including in the past; only their ends against the yellow curve have gaps; a green run joins its window's blue with no gap; fill and sky stay intact. `MountedSlackCapsTest` checks this on the emulator; this is the eyes-on check on a real station.

Open `https://slackwater.xyz/currents/flat-point`, set the comfort current to 0.5 kn in Settings, and use the commentary to reach the next Slack. Screenshot with the window in the future, then slide until a slack window sits in the faded past and screenshot again. Zoom into each screenshot at the window's ends. Record both screenshots and a sentence per rule. Repeat once with the comfort current Off: the green stroke breaks from the yellow curve on both sides.

## Recording results

Put raw files under `docs/validation/evidence/device/<model>/`. Benchmark videos and traces are large; commit the results JSON, conditions and screenshots, and keep traces and videos out of the repository unless a result depends on one. Then:

- Add a dated section to [android-performance.md](android-performance.md) with the device conditions, the `benchmark-spread.mjs` tables, the budgets and the hand-timed tables, and update its open-measurements table.
- Add the accessibility, fold, DST and slack-cap results to [accessibility.md](accessibility.md) under their scenario rows, replacing "Pending" with the result and a link.
- Tick the matching items in #27.

[spec]: https://github.com/openwatersio/slackwater-ios/blob/96567d88e93baad6cee27ef533a1e99aa1a2f2a0/docs/scrubber.md#17-conformance-scenarios
