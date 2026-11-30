# Android accessibility and conformance checks

Use these checks with the [Android parity ledger](../ios-parity.md). The tables preserve the scenario titles and numbering from iOS revision `6457d71b46af0e1c3310e1f8688dffc0db102d33`, including both detail scenarios numbered 31. The middle column names related Android tests. A model or storage test covers only that layer. Each final column gives the outstanding end-to-end check for its feature. Source wording that names an iOS control maps to its Android equivalent, such as TalkBack heading navigation, system location permission, or the native print and document pickers.

## Verified on Android

On November 6, 2026, the API 37 arm64 Google Play emulator (build CE2A.260420.051.A2) ran the debug app based on `9601dd6` with the changes in this PR.

| Surface | Evidence |
|---|---|
| Friday Harbor alert chart, English phone | With TalkBack 17.0.0.889642762 active, successive Tab presses moved the visible accessibility focus through Data and licenses, the tide plot, Show chart events, Set an alert, My alerts and Station calendars. [Four consecutive focus rings](evidence/talkback-keyboard.png). Spoken gesture traversal still needs a listener check. |
| Alert chart actions | `AlertDetailPlotDeviceTest` selects a tide row, moves five minutes using an accessibility action and the right arrow in RTL, selects previous and next events, and returns to now. A component fixture selects an online-current slack with alerts unavailable. The tests exercise chart actions and collection rows independently of the speech engine. |
| Dated shortcut | `QueryActivityTest` verifies both high tides for July 16 at Friday Harbor. `QueryLayoutTest` scrolls the submit button and both dated event rows into view, and checks each line of text for truncation and clipping. |
| Station card contrast | On November 13, 2026, a [screenshot of the station list](evidence/dark-theme/station-list.png) on the API 37 arm64 emulator, with the device in light mode, sampled the card fill at #17282A. Against it, body text (#F3F5EF) reads 13.92:1, high teal (#2DD4BF) 8.21:1, low amber (#FBBF24) 9.16:1 and go green (#88B868) 6.63:1. At the card's past fade the same inks read 2.48–3.97:1; past moments are context, and the detail page's event rows give their times as text. Computed from `WaterColors`, the page surface (#0C1B24) behind the dated shortcut and search gives 15.96:1 for body text (#F3F5EF), 10.95:1 for secondary text (#C2CFCF) and 10.51:1 for the shortcut's tide curve in primary green (#A4D77D). Settings and the other dialogs draw on `surfaceContainerHigh` (#21353E), where the same three read 11.63:1, 7.98:1 and 7.66:1. Before its basemap loads, the map's [loading cover](evidence/dark-theme/map-loading.png) draws the page surface, so the light system bar icons stay readable. Bottom sheets (Premium, summary and printable tables) draw on `surfaceContainerLow` (#12232C), sampled where a [Premium sheet](evidence/dark-theme/premium-sheet.png) opens over Settings, and the same three read 14.68:1, 10.07:1 and 9.67:1 there. Sky backgrounds and current states are in the next row. |
| Sky and current-state contrast | Sampled from screenshots of the mounted detail page; see [Sky, current-state and greyscale evidence](#sky-current-state-and-greyscale-evidence) below. Against 4.5:1 for normal text and 3:1 for large text: at noon, with the sky at its brightest under the lead, the white state word reads 5.40:1, the value 4.95:1, the unit 4.82:1 and the clock 4.55:1; at 7:50 the clock reads 6.54:1 and at 16:40 6.44:1. The pills read 9.11:1 or better on their capsule. Below the floor: the ebb set (`W`, #E8A33D) reads 2.50:1 at noon and the flood set (#4A9FD8) 2.75:1 at 16:40, and the provisional attention ink (#EF6F4A), not captured, computes to 1.81:1 on the noon ground. These follow scrubber §9.2 as iOS does, without the lift §14 gives the rate warning; [slackwater-ios#980](https://github.com/openwatersio/slackwater-ios/issues/980) asks which the spec wants. Hanging readings over the horizon band read 3.85:1 before their shadow, the floor iOS's `testLeadInkClearsLargeTextContrastOnEverySky` records for white caption chrome over that band and leaves to its #438. Event times on the water fill read 8.16:1 (high teal) and 11.31:1 (low amber). |
| Greyscale reading | Converted to greyscale, the [detail strips](evidence/sky-contrast/greyscale-detail.png) and [list cards](evidence/sky-contrast/greyscale-list.png) still tell high from low by the to-bar glyphs and the hanging value's side, direction by the set arrow and compass point, and magnitude by the printed values. A slack keeps its event time below the strip, and the lead and commentary name it in words when it is selected or next. By relative luminance from the palette hexes, the go stroke (0.41) and the window blue (0.44) look alike in greyscale, while the yellow curve (0.62) stands apart from both; the contract carries slack in text. |
| System animations off | `ReducedMotionTest.detailOpensOnNowAndCommentaryAndNowLandWithoutTravel` sets the system animator duration scale to 0, opens Friday Harbor through its station link and steps a paused frame clock. The strip opens on now and stays put for 60 frames, and a commentary tap and a Now tap each land in one frame. With the detail page forced to ignore the setting, the opening's travel fails the test. |
| Slack caps on the mounted chart | `MountedSlackCapsTest` captures `TimelineCanvas` over its live daytime sky and flood fill, with an 8 kn speed ramp. With a comfort current set, the green zero stroke joins the blue window with no break, and only the window's outer ends break from the speed ramp, in the future, in the past at its faded strength, and with now inside the window. With comfort current Off, the green stroke breaks from the yellow curve on both sides. In each gap the sky above and the fill below match the ground 6 dp away. Removing the gaps, breaking the green-to-blue join or dropping the past fade each fails the test. |

In a separate API 37 arm64 emulator run based on `fb73156`, all four `ChartKeyboardChronologyTest` cases passed. Injected Right and Left keys moved Friday Harbor’s focused chart across midnight and the repeated Pacific hour and back. The test checks the accessible date, time and zone in English LTR and an Arabic RTL test configuration.

In the debug build based on `b22a084` on the API 37 arm64 emulator, `SearchBackFocusTest` focuses the station list’s Search button in keyboard mode and opens the text field with Enter. After the soft keyboard is dismissed, Android Back closes search and returns focus to the same button. A second Enter reopens the focused text field.

On API 37, `expandedSearchBackPreservesTheLinkedStationUntilTheNextBack` exercised the two-pane layout. Back dismissed Search and retained the linked Newport News page. A second Back returned to the current station.

The layout test passed at the following activity sizes reported by Android. The expanded and landscape cases used display overrides on the same emulator.

| Activity (dp) | App locale | Font scale | Animator duration scale |
|---|---|---:|---:|
| 411 × 914 | en-US | 1.0 | 1 |
| 360 × 800 | fr-CA | 2.0 | 0 |
| 1200 × 540 | fr-CA | 2.0 | 0 |
| 1067 × 1707 | fr-CA | 2.0 | 0 |

### Sky, current-state and greyscale evidence

On November 29, 2026, the API 37 arm64 Google Play emulator (build CE2A.260420.051.A2) ran the debug app based on `108c678` with this change. The display was overridden to 1080 × 1920 px at 420 dpi, English (US), font scale 1.0 and system animations on, except where `ReducedMotionTest` turns them off. Station links opened each page at a fixed moment on December 1: Friday Harbor [at noon](evidence/sky-contrast/tide-noon.png) and [at 7:50](evidence/sky-contrast/tide-sunrise.png), and the measured current at Deception Pass [at noon](evidence/sky-contrast/measured-current-noon.png) and [at 16:40](evidence/sky-contrast/measured-current-dusk.png). Each contrast figure takes the median colour of a box's border pixels around a label as its ground and the pixel inside furthest from it in luminance as its ink. The greyscale images are those screenshots and the station list with their colour removed. The Deception Pass captures predate #221, so their strips show the dashed zero line where a measured current now draws the threshold pair. A tide strip still draws the zero line, and #221 did not change the sky or the lead labels these figures measure. Online and derived gates need their downloads and were not captured.

The [station list (#4)](https://github.com/openwatersio/slackwater-android/issues/4), [timeline (#5)](https://github.com/openwatersio/slackwater-android/issues/5), [detail scrubber (#6)](https://github.com/openwatersio/slackwater-android/issues/6), [map (#7)](https://github.com/openwatersio/slackwater-android/issues/7) and [translations (#16)](https://github.com/openwatersio/slackwater-android/issues/16) supply the remaining screens and locales. Repeat the checks below on those surfaces, including a foldable that supports posture changes.

## Device checks

Record the commit, build variant, device or emulator, Android API, screen size/posture, locale, font scale, animation setting, TalkBack version and test date with each result. Attach a screenshot for layout, a traversal or action transcript for speech, and before/after selected instants for navigation. Record observed failures against their scenario titles. These manual checks await device evidence. The [physical-device runbook](device-runbook.md) gives the setup, steps and pass rules for the fold, keyboard and RTL, TalkBack listening, reduced motion, greyscale, DST and slack cap checks.

| Setup | Action and expected result |
|---|---|
| Phone, TalkBack | Navigate by headings through My Location, Favorites, Near Me and Recents. Traverse cards as single controls, then open detail and traverse the event table. Each event announces its type, station-local date, time, and known value. Activating it selects that instant. |
| TalkBack on tide, measured/vector current, derived and online detail | Adjust the timeline forward and back five minutes, then invoke next/previous event. Compare speech, lead, and table selection, including the last reachable event. Verify unknown speed and direction are spoken honestly. |
| Phone, keyboard and RTL | In English and an RTL locale, tab through search, chart controls and dated events. Operate controls from a hardware keyboard and confirm dates advance chronologically across midnight and DST. The station search return path has emulator coverage above. Check focus restoration for other controls and repeat the traversal with a physical keyboard. |
| Phone at maximum font and display size, tablet at expanded width | Check translated long names, dates and values in portrait, landscape and split screen. Read each control and event without overlap or truncation of its meaning. Inspect effective touch bounds for at least 48 × 48 dp. |
| Foldable, folded and unfolded | Follow scrubber scenario 38 at `6457d71` (Fold) in both directions, including while the schedule loads. Record selected instant, week, and first visible content. |
| System animations disabled | The emulator covers opening, commentary and Now (above). On a device, change day, select an event and settle near a target, and confirm focus stays put. |
| Greyscale and normal colour | The emulator covers the list, a tide and a measured current (above). Repeat on a device with the system colour correction set to greyscale, on online and derived gates and an unavailable station, with a provisional value showing. Measure each against 4.5:1 for normal text and 3:1 for large text and essential graphics. |

## Station list and search

[Reference scenarios, §14](https://github.com/openwatersio/slackwater-ios/blob/6457d71b46af0e1c3310e1f8688dffc0db102d33/docs/list.md#14-conformance-scenarios).

| Scenario | Related Android test | Pending device check |
|---|---|---|
| 1. Group order | `StationGroupsTest.groupOrderWithAFixAFavoriteAndARecent` | With a fix, a favorite, and a recent, the list shows My Location, Favorites, Near Me, Recents, then the footer. |
| 2. One home | `StationGroupsTest.eachStationHasOneHomeAndSavedListsStayIntact` | A station that is both a hero and a favorite appears only as a hero; a favorite that is also recent appears only in Favorites. Removing the hero station's favorite later restores nothing that was not stored. |
| 3. Namesakes | `StationGroupsTest.namesakesCollapseInNearMeAndTheChoiceWins` | Two nearby tide stations named the same appear once in Near Me; after choosing the farther one on its detail, Near Me shows that one. |
| 4. Filter | `StationGroupsTest.seriesFilterNarrowsNearMeOnly` · `StationSearchTest.theSeriesFilterFillsTheLimitWithThatSeries` | Choosing Currents narrows Near Me and search to currents and leaves heroes, favorites, and recents untouched. Tapping Currents again returns to All. |
| 5. Denied | `StationGroupsTest.withoutAFixTheLastOpenedPlaceAnchorsFiveCards` | My Location shows the amber card and names the last-opened place used for distances; "Go to Settings" opens the app's settings, and Near Me shows 5 cards ranked from that place. |
| 6. Not determined | `LocationSlotTest.notAllowedOffersThePromptUntilTheSystemRefusesIt` | With no ask in flight, the slot shows the green card; "Find tides near me" raises the system prompt. |
| 7. Authorized, no fix | `LocationSlotTest.allowedWithoutAFixIsLocatingUntilTheRequestFails` | The slot shows "Finding your location…" and Near Me shows 5 cards. |
| 8. First launch, no fix | `StationGroupsTest.firstLaunchRanksFromAnnapolis` | My Location says "Showing places near Chesapeake Bay"; Near Me keeps that proper-name heading in every language and ranks from Annapolis. |
| 9. Second hero | `StationGroupsTest.aSecondHeroOnlyWithinTheCrossSeriesRadius` | A fix within 20 km of both a tide and a current station shows both as heroes; tapping one opens only that one. |
| 10. Unfavorite | `UserStateStoreTest.favoritesAndRecentsSurviveReopenAndMigrateInOrder` | Swiping Unfavorite removes the station from Favorites and puts it at the front of Recents. |
| 11. Recents cap | `UserStateStoreTest.favoritesAndRecentsSurviveReopenAndMigrateInOrder` | Opening a seventh distinct station drops the oldest recent; re-opening a recent moves it to the front without duplicating it. |
| 12. Removed favorite | `StationGroupsTest.removedFavoritesKeepTheirSlot` | A favorite that leaves the catalog shows the removed card; "Choose another station" offers five nearby stations and puts the choice in the same slot; Remove deletes it without adding it to Recents. |
| 13. Empty query | `StationSearchTest.anEmptyQueryReturnsTheNearestSixtyAndSaysSo` | Opening search shows the 60 nearest stations immediately with the truncation notice. |
| 14. Name before region | `StationSearchTest.nameMatchesRankBeforeRegionThenAliasThenDistance` | A query matching one station's name and another's region ranks the name match first. |
| 15. Superseded query | `SearchNoticeTest.noticesAndCardsChangeTogetherAfterRapidEdits` | The device test checks notices and cards during rapid edits inside the debounce. An in-flight ranking race is untested. |
| 16. Result tap | Pending | Tapping a result closes search and opens the station. |
| 17. Pending Canadian card | Pending | A queued Canadian station shows its place in line in place of the reading, a skeleton curve, and its full card height before data arrives. |
| 18. Current download | Pending | A Canadian gate with an early model keeps its reading and “~” before the speed alongside the ordinary download status and progress. |
| 19. Removed deep link | Pending | A link to a withdrawn station closes search and shows the Station unavailable section. |
| 20. Unknown deep link | Pending | A link to an id the app has never known leaves the list as it was. |
| 21. No search match | `StationSearchTest.noMatchesIsEmpty` | A completed search with no match shows "No matches" and keeps the series filter visible. The notice hides while a different query is ranked. |
| 22. Approximate fix | `LocationHeadingTest.anApproximateFixNamesItselfInsteadOfAPosition` | My Location says "Approximate location" instead of precise coordinates when iOS supplies reduced accuracy. |
| 23. Slack threshold | `StationCardThresholdTest.mountedCurrentCardRedrawsItsSlackWindowBeforeTheNextTick` | At a fixed instant, the mounted card draws a blue slack window when the threshold turns on, widens it when the threshold increases, and removes it at Off. The component case uses bundled Tacoma Narrows predictions and steps the global comfort current. `StationCardThresholdTest.listCardReflectsComfortCurrentChangedThroughSettings` changes the global threshold through the list footer’s Settings sheet, checks that the same card stays mounted, and verifies its blue window appears at 0.5 kn and disappears at Off. The map preview has no separate host-level check. `SlackWindowPreviewAccessibilityTest.exampleAnnouncesOffAndUpdatedDurationAtNarrowWidth` covers the Settings example at 120 dp. |
| 24. Heading navigation | Pending | With a fix, a favorite, and a recent, the headings rotor steps through My Location, Favorites, Near Me, and Recents, and stops on nothing inside a card. |
| 25. Resume and live readings | Pending | Leave the app overnight, then reopen it with the list and a selected detail visible. Mounted cards refresh immediately, keep updating every 60 seconds while active, and preserve the selection and scroll position. A map preview keeps its eager first frame until the next tick. After midnight, online current cards select the current day’s cached window without a network request. |

A recent station has a keyboard-focusable Remove button with the station name. `StationListTest.keyboardCanRemoveOneRecentAndKeepTheOthers` reaches the card and button with Tab, checks the card’s TalkBack Remove action and activates the button with Enter.

### First-launch location prompt

On a disposable emulator, install the debug app and instrumentation APKs with `./gradlew :app:installDebug :app:installDebugAndroidTest`, select that emulator with `ANDROID_SERIAL`, and run `./scripts/test-location-prompt.sh`. The script clears all data for `io.openwaters.slackwater.android` before and after the test and requires the installed target to be debuggable. It preserves data between the two launches and force-stops the app before each instrumentation process.

On API 37 the real permission controller showed its location dialog while the unseen tour was on Friday Harbor’s reading step. After denial, the stored ask flag was set. The next process reopened the tour without an automatic prompt. Returning to the list and choosing “Find tides near me” showed the permission dialog again. The Android CI device matrix runs both phases separately from the suite that pre-seeds the list preferences.

## Station detail

[Reference scenarios, §18](https://github.com/openwatersio/slackwater-ios/blob/6457d71b46af0e1c3310e1f8688dffc0db102d33/docs/detail.md#18-conformance-scenarios).

| Scenario | Related Android test | Pending device check |
|---|---|---|
| 1. Tide page | Pending | shows header, scrubber, Range and Moon, the nearby-current link when a current lies within 20 km, the schedule, the footer, collapsed Station details, and Nearby, in that order. |
| 2. Derived gate | Pending | shows "Shape only / No speed", links its reference port, and lists only slacks with no values. |
| 3. Online gate, never downloaded | `DetailConformanceTest.neverDownloadedOnlineGateHasAnAlternativeAndNoWeekBar` | shows the honesty card, no scrubber, no week bar, the "Try … instead" link, and the footer disclaimer and report menu ([§12.3 at `96567d8`](https://github.com/openwatersio/slackwater-ios/blob/96567d88e93baad6cee27ef533a1e99aa1a2f2a0/docs/detail.md#123-online-honesty-card)); the star still works. |
| 4. Unavailable station | Pending | has no star, no schedule, no tiles, and gives no reason. |
| 5. Opening | Pending | the schedule starts at today, today's day is open, and the row nearest now is highlighted. |
| 6. One open day | Pending | opening Wednesday closes Today; tapping Wednesday again closes it. |
| 7. Row tap | Pending | tapping a row moves the scrubber to that event, and the highlight lands on that row. |
| 8. Re-anchor | Pending | scrubbing past the end of the week and resting 600 ms moves the schedule to the selected day without moving the graph. On the online gate, resting near either end of the downloaded window moves the schedule to that day once a block covers it, and shows the extending card (§12.3) while one downloads. |
| 9. DST week | Pending | the schedule still shows seven local days, each with its station-local date. |
| 10. Eclipses | Pending | lunar rows show 🌘 and "Eclipse"; solar rows show a sun and "Solar Eclipse". |
| 11. Pick a week | Pending | picking a date three weeks ahead moves the bar's range to start that day, centres local noon of that day, and shows the Now pill. |
| 12. Return | Pending | Now restores today's range and the current instant. |
| 13. Date in the strip | Pending | tapping a date in the scrubber's day row opens the picker; tapping a sunrise moves the scrubber. |
| 14. Provisional current | Pending | the Next max value has a "~" and attention amber ink while the model is provisional. A bounded final model retains the mark and attention ink. |
| 15. Range follows the scrub | Pending | moving across an extreme flips the caption between "low to high" and "high to low", at a station whose swing is not marked. |
| 16. Seasonal station | Pending | a seasonally dominated station's Range tile reads "mostly seasonal" or "partly seasonal" and carries a calendar glyph, whatever its swing ranks. |
| 17. A marked swing | Pending | a swing in the top tenth of its fortnight captions "beyond normal here", or "the fortnight's biggest" when nothing in the window goes further, and carries the span glyph. An ordinary swing carries neither. |
| 18. The sheet opens anywhere | Pending | an ordinary station's Range tile is a button and its sheet leads with the three sections. |
| 19. A station with no bounds | Pending | a CHS station's sheet keeps the fortnight and the year, and drops only the section measured against the station's own ends — absent rather than empty or zeroed. |
| 20. The next bigger swing | Pending | tapping the first section's caption moves the scrubber to that swing and closes the sheet. |
| 21. A marked maximum | Pending | a current maximum in the top tenth of its own direction's fortnight captions "Strong flood · &lt;time&gt;", or "Hardest flood · &lt;time&gt;" when nothing in the window runs harder, and keeps its time in both. |
| 22. The Next max sheet | Pending | a harmonic current station's marked tile opens a sheet with the fortnight and the year sections, and no section measured against the station's ends. |
| 23. An online gate stays inert | Pending | its Next max tile is not a button — nine and a half days is not a fortnight to rank against. |
| 24. Moon jump | Pending | choosing "Next full" in the Moon sheet closes it and moves the scrubber to that night. |
| 25. Pushed link | Pending | following "Tide at &lt;port&gt;" and pressing Back returns to the current page as it was. |
| 26. Waiting page fills in | Pending | a queued Canadian station shows its place in line and becomes the tide detail when its download finishes, without navigation. |
| 27. Failed download | Pending | shows "Retry"; retrying moves it to the front of the queue. |
| 28. Share at now | Pending | sharing an untouched page shares the bare station link. |
| 29. Share a moment | Pending | sharing after scrubbing a day ahead includes that instant in the station's offset, and opening the link lands on it. |
| 30. Reduce Motion | Pending | with Reduce Motion on, opening a day shows its rows at once, and the first-run tour lands on each mark directly. The tour's moves are ordinary scrubber requests, so with Reduce Motion off each one rides or lands directly by scrubber §8, like any other request. |
| 31. A Norwegian tide | Pending | Andenes's footer names Kartverket, not TICON-4. |
| 31. Free | `StationScheduleTest.freeScheduleShowsTheWeekAndChecksPremiumBeforeOpeningTheSheet` | tapping Printable tables without Premium opens Support Slackwater and no table. |
| 32. Week and month | `PrintableTableTest.weekStartsAtAnchorLocalMidnightAndMonthUsesCivilDays` · `PrintPreviewTest.nativeChooserOpensFromDisplayedMonth` · `PrintPreviewTest.nativeSpoolerOpensFromDisplayedMonth` | with Premium the sheet opens on the schedule's week; Month shows the anchor's whole month, and share offers Print and Save to Files. |
| 33. Stored only | `PrintableTableTest.partialMonthOnlineBlocksPreserveGapsLocalValuesSetsAndBareSlacks` | an online gate's month past its stored block says "Predictions available … only." with the download hint; a gate with nothing stored has no row. |

## Timeline scrubber

[Reference scenarios, §17](https://github.com/openwatersio/slackwater-ios/blob/6457d71b46af0e1c3310e1f8688dffc0db102d33/docs/scrubber.md#17-conformance-scenarios). This page numbers the scenarios as at that reviewed commit, `6457d71`. At the pinned `8ae73ec`, slackwater-ios#973 inserts scenarios 23 to 25, and every later scenario's number is three higher.

| Scenario | Related Android test | Pending device check |
|---|---|---|
| 1. Ordinary opening | Pending | Given a complete current window and Reduce Motion off, opening starts two hours behind now, reaches now in 650 ms, and ends with the lead time equal to the centre time. |
| 2. Interrupted opening | Pending | A drag, tap, plot press, or host request during the opening cancels it; the drag continues from the strip's position when it began, without jumping to now. |
| 3. First drag | Pending | The first drag after opening, including one that starts on the lead's text, changes the lead and riding dot during the gesture, before release or snap. |
| 4. Direction | Pending | Dragging content left advances selected time; dragging it right moves selected time backward. |
| 5. Momentum | Pending | A flick continues natively, updates the lead during motion, then evaluates the magnet once. |
| 6. Near target | Pending | Resting 3 units (10 minutes) from a tide extreme animates to its exact instant. |
| 7. Outside capture | Pending | Resting 4.5 or more units from every target remains where released, including 40 minutes before a low. |
| 8. Already parked | Pending | Resting within 0.5 unit of a target starts no redundant animation, and the lead shows the target's exact instant. |
| 9. Request during motion | Pending | A commentary request issued during a fling (the visible pill is inert while the strip moves, §6.4), or a schedule-row tap during a ride or the opening, stops that motion and goes to its own target; no later momentum or ride frame overwrites the request. A request during a drag waits for the finger to lift. |
| 10. Now during settle | Pending | A return to now that arrives during a magnetic animation or a ride, such as a scene reactivation (the visible pill is inert while the strip moves, §6.4), cancels the animation, refreshes now, lands home, and removes the Now pill. |
| 11. Reduce Motion | `ReducedMotionTest.detailOpensOnNowAndCommentaryAndNowLandWithoutTravel` covers opening, commentary and Now with the system setting. | Plot taps, picker, shared-link, schedule-row, and sheet selections, and a drag-end magnetic settle land directly with no travel, and the pill row appears without an opacity animation. |
| 12. Resize | Pending | Rotate or resize after scrubbing. The lead time and centre time remain equal and unchanged. |
| 13. Cross midnight | Pending | Scrubbing continuously across midnight changes the day chrome without discontinuity or a page transition. Where sunset falls after local midnight (western Alaska in summer), the night band runs from that sunset to the sunrise that follows it, the afternoon carries the daylight tint, and each day name sits in daylight. |
| 14. DST | Pending | On a transition week, the civil day occupies 23 or 25 hours at the same 18-unit/hour scale; sunrise, sunset, and noon remain correct locally. |
| 15. Window edge | Pending | No event label is clipped at an edge: an event within 1.5 hours of a loaded edge draws no mark, reading, or time. No direct control or commentary advertises a target that cannot be centred over valid data, and every programmatic move lands on a reachable centre. A drag stops at the loaded edge without overscroll. |
| 16. Tide turn | Pending | At an exact high, the lead says High, the high's reading hangs below its dot, and the commentary advances to the following event. |
| 17. Fast tide | Pending | At 0.6 m/hr or faster, the lead's state carries the rate in the ramp's lifted colour, with the glyph. A run that reaches that rate has one commentary stop, `Fastest rise` or `Fastest fall` at its fastest point in the peak rate's lifted ramp colour, named until the selection reaches it; the run's high or low, or an earlier sunrise or sunset, is next after that. A passed peak is never named again. |
| 18. Measured slack window | `CurrentWindowsTest.weakWaterIsNotSlack` | The curve is yellow outside the slack windows, graph blue across interpolated window edges, and has a short green stroke at the zero instant. The lead says Slack only within a second of zero and Flooding or Ebbing elsewhere in the window. At a weak station whose window covers a maximum, the lead says Max flood or Max ebb on it. |
| 19. Short slack window | `CurrentWindowsTest.offLeavesOnlySlackInstant` | A fast reversal whose bracketing samples both exceed the comfort current still has a window, interpolated where the line crosses ±threshold. A window narrower than a turn dot is not drawn. The zero instant keeps its short green stroke, event time, magnetic target, and Slack commentary stop even with comfort current Off. A current that never reaches zero has no slack mark. |
| 20. Different current peaks | Pending | Equal speeds have equal thread colours across stations; a 6 kn and 12 kn peak do not both become local “maximum red.” |
| 21. Derived gate | Pending | The lead has no number or bearing, the shape has blue zero-fading fill beneath its positive half only and no speed thread, and only known slack instants get green dots, each with its time in the event-time row; there is no dashed zero line. |
| 22. Past/future | Pending | A graph with now in view has a 35%-opacity past stroke and full-strength future stroke split exactly at the absolute-now dot. |
| 23. Adjustable value | Pending | A non-touch increment changes selected time by five minutes and announces a dated, station-local lead value, with the set on a measured current wherever the lead shows one (§9.2) and no provisional `~`; the next- and previous-event actions park exactly on a magnetic target, or at the nearest reachable centre when the target lies within half a viewport of the content edge. |
| 24. Direct controls | Pending | Commentary and Now meet semantic target sizes and expose their visible meaning without requiring the canvas labels. |
| 25. No-colour reading | Greyscale screenshots of tide and measured current strips (above). | Repeat with the device's greyscale colour correction, including a derived gate's schematic unknown and an online gate. |
| 26. Larger text | Pending | At the largest accessibility size the lead value and its pad grow together, the plot and chrome rows move down without overprinting, and commentary and Now share one row. |
| 27. Chunk seam | `TimelineChunksTest.browsingWeeksAcrossDstKeepsEverySeamContinuousInBothDirections` covers spring and fall at the timeline layer. | On a device, scrub several weeks forward and back across DST. Check for sample gaps, duplicate events, broken night bands or a jump in the selected instant. The left edge must stay fixed until motion settles. |
| 28. Scale | Pending | A new visible peak can expand the plot with a 300 ms glide; ordinary chunk churn leaves it stable. Curve and riding dot share each frame's scale, and Reduce Motion adopts directly. |
| 29. Plot tap | Pending | A tap selects its moment or a magnetic target strictly within 4.5 units and rides to a reachable centre time, holding left-edge chunk publishes until it lands. |
| 30. Date or sun tap | Pending | A tap nearer the drawn date than any sun time stops motion and opens the picker where the host can change dates; a sun tap centres that event. With the sun, moon and stars switch off, every day-row tap is the date's. |
| 31. Sun commentary | Pending | Sunrise or sunset wins over a later water event, has no provisional tilde, and advances after landing. A fast run's peak is a water stop like any other. With the switch off, the commentary names only water stops. |
| 32. Dated lead | Pending | Crossing midnight changes the displayed local date. A one-digit hour occupies the same clock width as a two-digit hour. |
| 33. Foreground return | Pending | A home selection follows refreshed now; a selection away from the old now stays where the person left it. Either way, when the refreshed now falls on a new station-local day, the Today, Tomorrow, and Yesterday labels move with it. |
| 34. Far destination | Pending | A shared link opens at its requested instant, and a picked week at station-local noon of the picked day unless the selection already lies inside that week's window, with data on both sides. A picked day, link, or Now within seven days of travel rides there; over seven days it lands without travel. Now restores the current schedule. |
| 35. Model replacement | Pending | A refined CHS model or changed slack threshold refreshes the graph and readout while preserving the selected instant. |
| 36. Slack caps | `ChartSlackCapsTest.onlyOuterCapsBreakTheStrokeInFutureAndPast` samples the detail renderer on an Android bitmap. `MountedSlackCapsTest` checks the mounted chart over its live sky, fill and speed ramp. | None on the emulator. The [Deception Pass screenshot](evidence/sky-contrast/measured-current-noon.png) shows the same caps on a real station, captured before the threshold pair replaced the zero line. |
| 37. Solar eclipse | Pending | At a locally visible partial eclipse, the sun has a bite and the moon remains visible, and greater obscuration darkens the backdrop. The strip marks greatest eclipse with the same small `🌘` a lunar eclipse gets, and greatest eclipse is the eclipse's only magnetic target; its other contacts are not. |
| 38. Fold | Pending | Unfolding after scrubbing lands on the folded instant, including one weeks from now; folding while home lands on refreshed now. Both directions keep the chosen schedule week. A schedule in the upper half of the viewport returns to view after its data loads; a glimpse at the bottom leaves the chart in view. Scrolling while data loads cancels the pending schedule restoration. |
| 39. Reach row | Pending | A harmonic or fitted current whose model peak for its year stays under the make-way anchor draws the maximum-time row; one whose peak reaches it, and every online or derived gate, omits the row. Picking another week or scrolling across springs changes neither. |
