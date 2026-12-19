# Release-candidate audit

This audit covers the parts of [#17](https://github.com/openwatersio/slackwater-android/issues/17) that need neither Play Console nor a handset: the candidate's checks, its license and asset inventory, the listing copy and the Data safety answers. Everything was checked on December 3, 2026.

| What | Value |
| --- | --- |
| Commit | `3953ac94a65c33a15120789d0a539c703442f79f`, the head of `main`, with the Slackwater engine at `743c2b6` (1.0.0-beta.18) |
| Local build | That commit with the notice text of the change that added this document. macOS on arm64, OpenJDK 17.0.21, Node 24.20.0; unsigned, version code 1 |
| Signed bundle | The `bundle` artifact of [Play upload run 47099408800](https://github.com/openwatersio/slackwater-android/actions/runs/47099408800), version code `26120347`, uploaded to internal testing as a completed release. It was built from `e5cb922c51b28c31d35b18ff0a04102eead81a10`, the commit before the engine moved; no signed bundle of the audited commit existed yet |
| Signed bundle SHA-256 | `2279004f7303be2257a4c4fdaf7ca779c10e1f346b2c51e909f316037987eadd` |

## Before promoting a build

The notices in every build uploaded so far, the signed bundle above included, lack UTide's MIT license for Foreman's tables, the engine's NOAA notice and Open Water Software's copyright lines. The closed candidate has to be a nightly built from a commit that holds the notice text this audit checked. Such a commit has `scripts/check-notices.mjs`, and Android CI runs it. Confirm the candidate includes the adaptive launcher icon and use its matching Play graphics as described in the [Play Console runbook](../play-console-runbook.md#part-4-closed-testing-release-17).

## What needs a decision

The items below record the audit findings. Open items still need the owner's decision.

1. **Launcher icon (resolved in source).** The candidate used Android's default icon. The app manifest selects the moon-and-waves adaptive icon. The matching listing graphics are ready for [manual Play Console upload](../play-console-runbook.md#part-4-closed-testing-release-17).
2. **Offline map downloads and OpenFreeMap's terms.** The [terms of service](https://openfreemap.org/tos/), last updated November 24, 2026, say "Your app may let users download areas for offline use if each download is" "at most 3,000 tiles and at most 50 MB", "made with at most 4 parallel requests" and "sent with a unique User-Agent identifying your app", and that larger areas "can be saved as several separate downloads, each started by the user and each within these limits". The app downloads chart packs automatically, up to `CHART_TILE_LIMIT` tile locations (`ChartTileBudget.kt`), and MapLibre's HTTP client allows 20 requests per host (`HttpRequestImpl` in `android-sdk-opengl` 13.7.1). The [chart pack validation](chart-packs.md#production-footprint) measured one location's packs at 2,632 tile paths and 202,707,599 summed region bytes. The User-Agent does name the app: MapLibre sends the app's name, version and package ahead of its own. The terms give `info@openfreemap.org` for "anything else". Recommendation: write to OpenFreeMap before the closed release and describe what the app downloads. The iOS app loads its map resources from Open Waters, per the privacy policy.
3. **Gauge requests and the privacy policy.** The [published policy](https://slackwater.xyz/privacy/), effective December 17, 2026, covers the iOS and Android apps and the website. Before closed testing, disclose Stillwell and CHS observation requests, including periodic widget requests, local retention and the nearest-station case below. Confirm service retention and the Play Data safety answers with the release owner.
4. **The support page names only Apple devices.** <https://slackwater.xyz/support/> says "Slackwater runs on iPhone and iPad with iOS or iPadOS 26 or later, and Apple Watch". It is the listing's support URL and the app's Help link.
5. **Exact alarms.** The build declares neither `SCHEDULE_EXACT_ALARM` nor `USE_EXACT_ALARM`. See [Exact alarms](#exact-alarms) for what that does and the recommendation to ship the closed build as it is.
6. **Approximate location in Data safety.** See [Location](#location). The recommendation is to declare it as collected and shared for app functionality.
7. **Listing copy.** [Listing copy](#listing-copy) has the wording now in `store/play-listing.json`. It says that alerts, station calendars, printable tables and chart controls belong to Premium, and how Premium is sold. Every build sells Premium and offers the monthly free day, so a tester can try those features for a day without buying.
8. **Listing languages.** `store/play-listing.json` has en-US only. The iOS listing also has es-MX and fr-CA, and the app ships in the languages `locales_config.xml` lists.

## Checks

| Check | Result |
| --- | --- |
| `node scripts/sync-upstream.mjs`, then `git status --porcelain --untracked-files=all -- app/src/main/assets` | Pinned sources and packaged assets verified; no asset changed |
| `node scripts/sync-upstream.mjs --check` | Passed |
| `node scripts/export-strings.mjs --check` | "Verified 384 shared strings in 16 locales at d682274c4e9ca06e6f10367d0b87af7db23238cb" |
| `node --test scripts/*.test.mjs` | 48 passed, 0 failed |
| `node scripts/check-notices.mjs` | Passed: the notices hold the whole text of each vendored license and notice file |
| `python3 scripts/check-wrapper-source.py` | Passed |
| `./gradlew :core:test :app:testDebugUnitTest :app:lintRelease :app:bundleRelease` | Build successful. `:core:test` 326 tests and `:app:testDebugUnitTest` 155 tests, no failures, errors or skips. Lint: 0 errors, 114 warnings |
| `python3 scripts/check-apk.py` on the local unsigned bundle | "Verified 17 bundle assets, uncompressed TCDB, and fixture exclusion." |
| `python3 scripts/check-apk.py` on the signed bundle | The same line |
| `jarsigner -verify` on the signed bundle | "jar verified." |
| `keytool -printcert -jarfile` on the signed bundle | `CN=Slackwater upload, O=Open Waters`, SHA-256 `B4:9D:3A:6A:DC:1A:6D:78:47:35:C4:B2:5C:65:F1:EE:5D:94:66:B8:6E:EB:67:DB:AD:A2:FF:C6:18:CE:C4:58`, the upload certificate in the [Console runbook](../play-console-runbook.md#values-the-console-needs) |
| [Android workflow run 47229693557](https://github.com/openwatersio/slackwater-android/actions/runs/47229693557) on the commit | `build`, `build-jdk17`, and `device` and `device-jdk17` on API 26 and API 37 all passed on the first attempt |

The local bundle is unsigned: this machine has no upload key, and `jarsigner -verify` reports no signature on it. The signed bundle is one commit older, and its `base/root/META-INF/version-control-info.textproto` names `e5cb922c`. The two hold the same entries apart from the signed bundle's three signature files. The assets, native libraries and resources are byte-identical except `third_party_notices.txt`. The dex files, baseline profiles, `d8.json`, the manifest and the version-control file differ, as the engine update, the version code and the commit would make them; the differences were not traced further. [Android workflow run 47024680106](https://github.com/openwatersio/slackwater-android/actions/runs/47024680106) passed on the signed bundle's commit.

The lint warnings that bear on the release:

- `MissingApplicationIcon` in the audited candidate (resolved by the launcher icon above).
- `MissingPermission` at `AlarmScheduler.kt:184`: `setExactAndAllowWhileIdle` without an exact-alarm permission. The call sits behind `canScheduleExactAlarms()` and catches `SecurityException`; see [Exact alarms](#exact-alarms).
- `AppLinkWarning`: the station link filter has no `autoVerify`, which [#13](https://github.com/openwatersio/slackwater-android/issues/13) owns.
- `DataExtractionRules`: `allowBackup` is `false`, and no `fullBackupContent` is set for Android 11 and earlier.
- `NotShrinkingResources`: reported against the benchmark build type. The release build type is not minified.

The rest are `UseKtx`, `UnusedResources`, plural-form, `StaticFieldLeak` and similar style warnings.

### Instrumented tests

CI ran the device suite on API 26 and API 37, under JDK 17 and JDK 25, on the commit; all four jobs passed.

A local run on an API 37 emulator (`sdk_gphone64_arm64`, Android 17 build `CE2A.260420.051.A2`, a read-only instance of the `google_apis_playstore` arm64 image) repeated the workflow's device steps:

| Step | Result |
| --- | --- |
| `./gradlew :app:connectedDebugAndroidTest` | 481 tests in 103 classes, no failures or errors, 7 skipped |
| The same with `-PpremiumEnabled=false`, limited to the five classes the workflow names | 13 tests, no failures or errors, 1 skipped |
| `scripts/test-location-prompt.sh` | Passed in 4 of 5 runs |

The location prompt run that failed timed out in its relaunch phase waiting for the tour's reading step: the screen held the Friday Harbor station page without the tour. Two review tools and a second emulator were loading the machine at the time. The run before it and three runs on a fresh emulator afterwards passed. The cause was not found, and the saved window hierarchy is the only evidence.

API 26 did not run locally. `adb shell` hung against the local API 26 arm64 emulator after it reported its boot complete, which resembles [#243](https://github.com/openwatersio/slackwater-android/issues/243); it was not investigated. CI's API 26 jobs are the evidence for that level.

The first local API 37 attempt lost its emulator before the suite started, at the same moment another session's emulator of the same AVD went away; its location prompt run had passed, and nothing else from it is counted above.

### The bundle

The signed bundle is 32.8 MB, and the local one is the same size to within 30 KB. In the signed bundle, uncompressed, native libraries are 41.8 MB, dex 32.8 MB and assets 12.7 MB.

- **Native libraries:** `libmaplibre.so`, `libandroidx.graphics.path.so` and `libdatastore_shared_counter.so`, for `arm64-v8a`, `armeabi-v7a`, `x86` and `x86_64`. Every `LOAD` segment of the `arm64-v8a` and `x86_64` libraries is aligned to 16,384 bytes. The 32-bit libraries were not read.
- **Assets:** in both bundles, exactly the files `upstream.lock.json` pins plus the generated `current-index.tsv`, each matching its pinned SHA-256, and AGP's two baseline profile files.
- **Compression:** a bundle is compressed throughout, and Play decides what its APKs store uncompressed from `BundleConfig.pb`. `check-apk.py` finds the globs for `tcdb` files and `currents.json` there. On an APK it checks that `stations.tcdb`, `currents.tcdb` and `currents.json` are stored; CI ran that on the release APK of this commit. The Play-delivered APKs have not been inspected.
- **Test code:** no dex file holds `FixtureSmoke`.

### The release manifest

Read from `app/build/intermediates/merged_manifest/release`.

| Permission | Declared by | Used for |
| --- | --- | --- |
| `INTERNET`, `ACCESS_NETWORK_STATE` | The app | Map tiles and Canadian predictions |
| `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION` | The app | Nearby stations and the map position, through the platform `LocationManager` while the app is in use. No background location permission is declared |
| `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED` | The app | Download progress; reminders and their rescheduling after a restart, where Premium is held |
| `READ_CALENDAR`, `WRITE_CALENDAR` | The app | Station calendars in the device's local calendar account (`ACCOUNT_TYPE_LOCAL`) |
| `RUN_USER_INITIATED_JOBS` | The app | Canadian downloads that continue after leaving the app |
| `com.android.vending.BILLING` | Play Billing Library | Purchases |
| `WAKE_LOCK`, `FOREGROUND_SERVICE`, `ACCESS_WIFI_STATE` | WorkManager and other libraries | Background work. No service declares a foreground service type |
| `…DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | AndroidX Core | Private receivers |

There is no `AD_ID`, no exact-alarm permission and no background location. `PremiumLinkActivity` is enabled and claims `slackwater://premium`. The components that libraries add are the Play Billing proxy activities, `GoogleApiActivity`, WorkManager's services and receivers, Room's invalidation service, the profile installer receiver and the Google DataTransport services.

## Licenses and notices

The app is GPL-3.0. Its About dialog (`AboutSettingsLinks.kt`) states the license, links the source repository and the privacy policy, and opens the credits, which are `app/src/main/res/raw/third_party_notices.txt`. That file holds the data credits, the full GPL-3.0 text and each library's license. The bundle records its commit, and `upstream.lock.json` at that commit pins every vendored source, so the public repository at that commit is the corresponding source for a build.

### Runtime dependencies

From `./gradlew :app:dependencies --configuration releaseRuntimeClasspath`. The license is the one each module's POM declares.

| Component | License | In the notices |
| --- | --- | --- |
| Slackwater engine, IWLS client, Slackwater database, Almanac (`io.openwaters`, built from `vendor/`) | MIT | Yes: the engine's `LICENSE` in full, which carries UTide's MIT license for Foreman's tables in `ForemanData.kt`; the database's license; Almanac's license and its Astronomy Engine notice. `scripts/check-notices.mjs` checks that `vendor/slackwater/LICENSE`, `vendor/almanac/LICENSE`, `vendor/almanac/NOTICE` and `vendor/slackwater-database/LICENSE` are each in the file whole |
| AndroidX, Compose, Material 3, DataStore, Room, SQLite, WorkManager, Window | Apache-2.0 | Yes |
| `datastore-preferences-external-protobuf` | BSD-3-Clause | Yes, as Protocol Buffers |
| Kotlin standard library, coroutines, serialization, atomicfu | Apache-2.0 | Yes |
| Okio, OkHttp 4.12.0, Timber, JetBrains annotations, Guava ListenableFuture | Apache-2.0 | Yes |
| Gson, JSpecify, Error Prone annotations | Apache-2.0 | Yes |
| FlatBuffers | Apache-2.0 | Yes |
| MapLibre Native Android 13.7.1 and the native code it bundles, MapLibre Gestures 0.0.4 | BSD-2-Clause, with the bundled libraries' own licenses | Yes, from MapLibre's `LICENSE.md` at the release tag |
| MapLibre Java 6.0.1 (GeoJSON, Turf) | MIT in its repository; its POM says Apache-2.0 | Yes, the MIT text |
| Play Billing Library 9.1.0 and Play services base, basement, tasks, location and places-placereport | Android Software Development Kit License | Yes, by name and link |
| Google DataTransport, Firebase Encoders, `javax.inject` | Apache-2.0 | Yes |

Play Billing brings in Play services location; no class in `billing-9.1.0.aar` refers to `com.google.android.gms.location`.

The Play Billing Library and Play services are not open source. Every other third-party component is under a permissive license, and no third-party code in the app is under the GPL. The app's own code is distributed by its copyright holder, with contributions under the [CLA](../licensing.md), which covers distribution through Google Play. Whether shipping a GPL-3.0 app with a proprietary billing library needs a written exception for people who rebuild it is a question for the owner; this audit did not answer it.

### Data and bundled assets

| Asset | What it holds | Credit in the notices |
| --- | --- | --- |
| `stations.tcdb`, `station-index.json`, `slugs.json`, `station-successors.json`, `station-tombstones.json` | Tide stations and their harmonic constants | NOAA CO-OPS, Kartverket (CC BY 4.0), DMI (CC BY 4.0), Japan Coast Guard, Japan Meteorological Agency, LINZ (CC BY 4.0), TICON-4 (CC BY 4.0), Slackwater database (MIT) |
| Station regions and countries in the index | Place names | GeoNames (CC BY 4.0), OpenStreetMap contributors (ODbL 1.0), Marine Regions (CC BY 4.0), Wikidata (CC0 1.0), as [#134](https://github.com/openwatersio/slackwater-android/issues/134) asks |
| `unavailable-stations.json` | Stations listed without predictions | TICON-4 non-commercial records (CC BY-NC 4.0), names only |
| `currents.tcdb`, `currents.json`, `current-index.tsv` | NOAA current stations | NOAA CO-OPS |
| `chs-stations.json`, `chs-current-gates.json`, `chs-gates.json`, `chs-tombstones.json` | Canadian station identities and gate recipes | Canadian Hydrographic Service, with the DFO terms clause |
| `fill-salish.bin`, `fill-salish.json`, `patches-salish.bin`, `patches-salish.json` | Salish Sea current field and channel patches | NOAA SSCOFS, GSC Canada West Coast DEM (Open Government Licence – Canada), NOAA National Bathymetric Source |
| Bright stars, in code | Star positions | Yale Bright Star Catalog through d3-celestial (BSD-3-Clause) |
| Map tiles, fetched | Basemap | OpenFreeMap, OpenMapTiles, OpenStreetMap contributors |

`scripts/catalog.test.mjs` checks that each data source in the catalog has its credit. The notices say their station and bathymetry credits follow the iOS About view at `b9fb68b7`; that file is unchanged at iOS commit `d682274c`, the pin when this audit ran.

## Listing copy

`store/play-listing.json` holds the copy. Lengths: title 29 of 30 characters, short description 74 of 80, full description 2,853 of 4,000; `scripts/listing.test.mjs` checks the limits.

| Claim | Finding |
| --- | --- |
| "more than 5,000 stations worldwide" | 5,044 bundled tide stations: 3,265 NOAA, 1,384 TICON, 216 DMI, 70 JMA, 56 LINZ, 33 Kartverket, 20 Japan Coast Guard |
| "across a hundred countries and territories" | The TICON station IDs carry 103 ISO 3166-1 codes. Some are territories, so the copy says so |
| "more than 2,500 NOAA current stations" | 2,556 |
| "23 Canadian passes", seven fitted and sixteen online | `chs-current-gates.json` has 23 entries, 16 marked `online` |
| Canadian tide stations download once, then work offline | 1,057 stations in `chs-stations.json`. The README describes the preview download and the on-device fit. The handset download, interruption and offline evidence is [#9](https://github.com/openwatersio/slackwater-android/issues/9)'s |
| "Predictions are made on your phone" | Bundled stations compute from the packaged databases. The only prediction requests go to the Canadian Hydrographic Service |
| "The map for your area and your favourite stations stays on your phone too" | Chart packs download automatically for the location, favorites, recents and downloaded stations. See decision 2 |
| "A resizable home screen widget shows the next event and the curve" | One widget provider with two- and four-column layouts ([home widgets](home-widgets.md)). The listing claims no refresh rate: WorkManager can defer a refresh, and each card shows when it was drawn |
| "Launcher shortcuts for the next low tide, high tide or slack window" | `ShortcutKind` is `LOW`, `HIGH`, `SLACK` |
| "in 16 languages" | `locales_config.xml` lists 16 |
| Sun, moon, twilight and eclipses | The code is present (`SunSheet.kt`, `MoonSheet.kt`, `SummaryMoon.kt`, `SkyScene.kt`). Behavior was not exercised by hand |
| "No account, no ads, no tracking" | No advertising or analytics library is in the dependency graph, and the manifest has no `AD_ID`. See [Data safety](#data-safety) |
| "the app is open source" | The About dialog links the repository |
| Premium | A release build shows the Support row, the Premium sheet with the yearly and lifetime plans, and the monthly free day. Without Premium, saving an alert, publishing a station calendar, a printable table, and hiding the sky each answer that Premium is required. Station calendars are local calendars on the device and sync nowhere |

Not verified here: the screenshots in `store/screenshots` against the build, and the feature graphic.

### The Premium paragraph

The listing's Premium paragraph names Premium's features and its yearly and lifetime purchases. It names printable tables, which the iOS paragraph it came from does not. The [Console runbook](../play-console-runbook.md#premium-in-release-builds-12) lists what else a release that sells Premium needs. Play's [subscriptions policy](https://support.google.com/googleplay/android-developer/answer/9900533) asks an app to disclose "the cost of your subscription, the frequency of your billing cycle, the automatic renewal terms", and names "in-app promotions, splash screens, and subscription plan selection screens" as where; it does not name the store listing. The paragraph gives the billing cycle and the renewal, and leaves the price to the Premium sheet, which shows the price Play returns for the account. Checked December 17, 2026.

## Data safety

The form is required: "All developers that have an app published on Google Play must complete the Data safety form, including apps on closed, open, or production testing tracks" ([Play Console Help](https://support.google.com/googleplay/android-developer/answer/10787469)). The same page defines the terms used below: "'Collect' means transmitting data from your app off a user's device", and data "only processed locally on the user's device and not sent off device does not need to be disclosed". It also says "You must reflect data collection or sharing carried out by such third-party code".

### What leaves the device

| Request | Carries | Code |
| --- | --- | --- |
| Map style, tiles, glyphs and sprites from `tiles.openfreemap.org` | The area viewed or downloaded, which includes the area around the device's location and saved stations; the IP address; a User-Agent with the app's name, version and package | `BASEMAP_STYLE_URL` in `NativeStationMap.kt`, `ChartPackManager.kt`, MapLibre's OkHttp client |
| Station list, metadata and predictions from `api-iwls.dfo-mpo.gc.ca` | The station and period asked for; the IP address; Android's default User-Agent. No identifier and no coordinates | `IwlsFetch.kt`, `IwlsTransport.kt` in the Slackwater IWLS client. Before Android 15 the connection also trusts the Sectigo R46 root in `res/raw/sectigo_root_r46.pem`, for this host only (`res/xml/network_security_config.xml`); the file matches `e071171e.0` in Android 15's [system certificates](https://android.googlesource.com/platform/system/ca-certificates/+/refs/heads/android15-release/files/e071171e.0) |
| Tide observations from `api.openwaters.io` (Stillwell) and `api-iwls.dfo-mpo.gc.ca` (CHS) | Station or gauge identifier, requested period and IP address. A nearest-station widget can reveal the area of the last fix. Detail requests run while open. Premium widgets also request readings in the background and cache recent measurements and source identifiers locally across restarts. | `TideObservations.kt`, `WidgetObservations.kt`, `StationWidget.kt` |
| Play Billing, through the Play Store app | The Play account's purchases of the two Premium products, asked of the Play Store app on the device. `PremiumStore.foreground` builds a `BillingClient` each time the app comes to the front, for every user, and `PremiumAcknowledgeWorker` builds one for a payment left pending or unacknowledged. The library brings Google's DataTransport, which can send the library's own diagnostics to Google | `PremiumStore.kt`, `PremiumAcknowledgeWorker.kt` |
| Links to slackwater.xyz and GitHub, the share sheet, and the problem report | Open in the browser or another app the user chooses. The problem report is a `mailto:` draft with the station, time and app version, which the user sends or discards | `AboutSettingsLinks.kt`, `ProblemReport.kt` |

Nothing else in the release dependency graph makes requests on its own. MapLibre Native has no telemetry module in this distribution. Google DataTransport, which the Play Billing Library uses to send its own diagnostics to Google, is in the bundle; its backend reads the device model, hardware, manufacturer, fingerprint, locale, country, network type and carrier code. The merged manifest gives it no provider that starts with the app, and nothing in the app calls it except the Billing Library. Google's documentation of what the Billing Library sends was not found: <https://developer.android.com/google/play/billing/security> and `/billing/integrate` say nothing on it.

### Answers for the closed candidate

| Question | Answer | Why |
| --- | --- | --- |
| Is all user data encrypted in transit? | Yes | The map and observation hosts use HTTPS, and the app targets API 37, where cleartext traffic is off by default |
| Does the app let users request that their data be deleted? | Confirm before submission | No app account. Confirm how Stillwell handles access logs before submission |
| Precise location | Not collected | Coordinates stay on the device: `LocationRepository.kt` uses the platform `LocationManager`, and no request carries them |
| Approximate location | See below | |
| Personal info, financial info, health, messages, photos, audio, files, contacts | Not collected | The app has no access to them and sends none |
| Calendar events | Not collected | Read and written in the device's local calendar account; no request carries them |
| Purchase history | Not collected | The entitlement stays on the device, and gauge requests include no purchase token. Their timing may suggest Premium or free-day access. For Play's own processing the help page says "you don't need to declare collection of the data that the payment service collects" when the app never accesses it and the service collects it directly |
| App activity, in-app search, other actions | Not collected | Searches run against the bundled catalog. A Canadian request names a station, which is not user-generated content or a search query |
| App info and performance (crash logs, diagnostics) | Not collected | No crash or analytics library. The Billing Library's DataTransport is the one open question; see [With Premium on sale](#with-premium-on-sale) |
| Device or other IDs | Not collected | No identifier is read or sent |

### Location

Review both tile and observation requests before submission. A nearest widget can periodically send the station closest to a foreground fix to Stillwell or CHS even after the app closes. Include that use when assessing approximate location, sharing, retention and the privacy policy. The app sends no coordinates, but its automatic chart packs ask OpenFreeMap for the region around the device's location, and the README says so: "Tile requests tell OpenFreeMap which areas you view or download, including areas around your location and saved stations." The help page says "Approximate location that is inferred, such as via IP address or Access Point Name, must be disclosed", and that IP addresses are disclosed "based on their particular usage and practices". OpenFreeMap's [privacy policy](https://openfreemap.org/privacy/), last updated October 8, 2026, says its access logs "do not contain IP addresses" and that Cloudflare may collect information under its own policy. OpenFreeMap is not Open Waters' service provider.

The requests do convey where the device is, coarsely: with location allowed, the app asks for the grid cells around its fix without the user choosing them (`desiredChartPacks`). They leave the device, which is the help page's definition of collection, and they go to a third party, which is its definition of sharing.

Recommendation: declare **Approximate location** as **collected** and **shared**, for **App functionality**, and optional, since the app works without location permission. Whether the processing counts as ephemeral depends on what OpenFreeMap and Cloudflare keep, which their policies do not settle; do not claim it. Moving the map to an Open Waters host would end the sharing and leave the collection. The alternative reading, that a tile address is not location data, makes the whole form "no data collected or shared"; this audit does not recommend it.

### With Premium on sale

Purchase history stays "not collected" while the app keeps the entitlement on the device and has no server. The Billing Library runs for every user, and with it DataTransport, which can send the library's diagnostics to Google.

Google's guidance, read December 17, 2026, names no Data safety type that the Billing Library requires. The [Data safety help page](https://support.google.com/googleplay/android-developer/answer/10787469) exempts what the payment service collects directly, and asks only to "consider whether your app collects other financial information, like purchase history". The Billing [integration guide](https://developer.android.com/google/play/billing/integrate) and [release notes](https://developer.android.com/google/play/billing/release-notes) through 9.2.1 say nothing about what the library sends, and the [Play services data disclosure](https://developers.google.com/android/guides/play-data-disclosure) does not cover it. So App info and performance and Device or other IDs stay "not collected". What the library sends off the device is not measured here; if a capture shows diagnostics leaving through the app's own process, declare App info and performance, Diagnostics, as collected for app functionality.

### Links the Console asks for

| Field | Value |
| --- | --- |
| Privacy policy | <https://slackwater.xyz/privacy/> (decision 3) |
| Website | <https://slackwater.xyz> |
| Support | <https://slackwater.xyz/support/> and `slackwater@openwaters.io` (decision 4) |
| Source | <https://github.com/openwatersio/slackwater-android> |
| Attribution | In the app under Settings, About, Data credits; the same text is `app/src/main/res/raw/third_party_notices.txt` |

### Other App content declarations

- **Ads:** none.
- **App access:** no sign-in. Tell the reviewer that the Premium features open with a purchase or with the free day on the Premium sheet.
- **Health apps and Financial features:** both declarations are required of every app with a closed track, including one with no such features ([health](https://support.google.com/googleplay/android-developer/answer/14738291), [financial](https://support.google.com/googleplay/android-developer/answer/13849271)). The app has neither.
- **Foreground service types:** none to declare. Downloads that outlive the app use a user-initiated data transfer job, which the [foreground service help](https://support.google.com/googleplay/android-developer/answer/13392821) recommends over the `dataSync` type.
- **Advertising ID:** not used; the manifest has no `AD_ID` permission.
- **Content rating and target audience:** not drafted here. The privacy policy says the app is not directed to children under 13.

Whether the Government apps and News declarations are asked of every app was not confirmed; the Console's App content page is the list.

## Play policy

| Point | Requirement | The candidate |
| --- | --- | --- |
| Target API | "New apps and app updates must target Android 16 (API level 36) or higher to be submitted to Google Play" ([Play Console Help](https://support.google.com/googleplay/android-developer/answer/11926878)) | `targetSdk` 37 |
| Play Billing Library | Versions 8 and 9 are supported; version 9's deadline for new apps and updates is August 31, 2028 ([deprecation FAQ](https://developer.android.com/google/play/billing/deprecation-faq)) | 9.1.0, the newest in the [release notes](https://developer.android.com/google/play/billing/release-notes) |
| Closed testing with 12 testers for 14 days | Applies to "personal developer accounts created after November 13, 2023" ([Play Console Help](https://support.google.com/googleplay/android-developer/answer/14151465)) | The account is an organization's. The page has no sentence about organization accounts |
| Listing accuracy | "All features available to the user should be clear and documented in your store listing" and "don't include any hidden, dormant, or undocumented features" ([Deceptive Behavior](https://support.google.com/googleplay/android-developer/answer/9888077)) | The listing names Premium's features and how Premium is sold, and the build sells it |

Neither the target API page nor the Billing FAQ says whether it applies to a closed testing track.

### Exact alarms

Play's [exact alarm policy](https://support.google.com/googleplay/android-developer/answer/13161072): "USE_EXACT_ALARM is a restricted permission and apps must only declare this permission if their core functionality supports the need for an exact alarm", with alarm, timer and calendar apps as the cases, and a Console declaration. For anything else: "consider using SCHEDULE_EXACT_ALARM permission instead. It provides the same functionality but access must be granted by the user." On Android 14 and later that access is "denied by default" for a newly installed app targeting Android 13 or higher ([Android 14 behavior change](https://developer.android.com/about/versions/14/changes/schedule-exact-alarms)). The policy page names no declaration for `SCHEDULE_EXACT_ALARM`.

The candidate declares neither. On Android 12 and later `canScheduleExactAlarms()` is therefore false, every reminder is set with `setAndAllowWhileIdle`, and Android may deliver it late. The app says so: an alert's status reads "Android may delay delivery". The app has no control that asks for exact access. On Android 8 to 11 reminders are exact.

A device sets reminders only while it holds Premium or a free day: saving an alert needs the entitlement, and `AlertReceiver` delivers nothing without it. Those reminders are inexact on Android 12 and later.

Recommendation: ship without the declaration. Measure how late reminders arrive on a handset with a license tester's purchase, alongside the purchase checks in the [Console runbook](../play-console-runbook.md#part-2-license-tester-purchase-checks-12). If the delay matters, declare `SCHEDULE_EXACT_ALARM` and link the system's Alarms and reminders setting from the alert status; `RescheduleReceiver` already handles the permission change. A tide app is not among the cases `USE_EXACT_ALARM` allows.

## Not checked

- Anything in Play Console: the App content page, the forms themselves, the track, the App bundle explorer and the APKs Play builds from the bundle.
- Instrumented tests on API 26 outside CI, and the cause of one failed local location prompt run.
- Anything on a handset: notifications, widgets, calendars, alarms and reminder lateness, downloads, TalkBack, performance.
- The Play-delivered APKs' compression. Only the bundle's `BundleConfig.pb` and CI's release APK were checked.
- The 32-bit native libraries' alignment.
- The screenshots and feature graphic against the build.
- Reminder delivery and lateness.
- What the Play Billing Library sends to Google.
- Purchases on a minified build.
- The text of each bundled MapLibre dependency's license against its upstream; the notices were checked for the presence of each component, not compared line by line.
- The parity ledger and #17's checklist, which another change owns.
