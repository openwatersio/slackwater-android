# Play Console runbook

This runbook covers the Play Console work that only the account owner can do: the Premium products and license-tester checks for [#12](https://github.com/openwatersio/slackwater-android/issues/12), verified station links for [#13](https://github.com/openwatersio/slackwater-android/issues/13), the closed testing release for [#17](https://github.com/openwatersio/slackwater-android/issues/17) and the tester invitation for [#123](https://github.com/openwatersio/slackwater-android/issues/123). Each part is one sitting and says where to go in the Console, what to enter, what to record and the pass rule. [Releasing to Google Play](releasing.md) describes the upload workflow these steps lean on.

Every step is marked:

- **No phone needed:** Console work, `curl` and Google's Digital Asset Links API, or an emulator.
- **Needs a phone:** the step's result only counts on a handset. Where an emulator gives a useful rehearsal first, the step says so and says what the emulator can't stand in for.

Record results as a comment on the issue the part belongs to, with the date, the build's version code and commit, and the device or emulator image. Play Console moves pages between releases; when a menu path below has changed, search the Console for the page's name.

## Values the Console needs

Enter these exactly. Each row says where the value is set, which is where to check it if the two ever disagree.

| Value | Where the code sets it |
| --- | --- |
| Package name `io.openwaters.slackwater.android` | `applicationId` in `app/build.gradle.kts` |
| Subscription product ID `io.openwaters.slackwater.premium.yearly` | `PremiumProducts.YEARLY` in `core/src/main/kotlin/io/openwaters/slackwater/android/core/premium/StorePurchases.kt` |
| One-time product ID `io.openwaters.slackwater.premium.lifetime` | `PremiumProducts.LIFETIME`, same file |
| Yearly base plan: auto-renewing, billing period one year | `PlayPremiumStore.offer` in `app/src/main/kotlin/io/openwaters/slackwater/android/premium/PremiumStore.kt` sells only a base plan (no offer ID) whose recurring phase is `P1Y` and renews without end |
| Station link paths `https://slackwater.xyz/tides/…` and `https://slackwater.xyz/currents/…` | The `StationLinks` and `StationLinksByPrefix` aliases of `MainActivity` in `app/src/main/AndroidManifest.xml` |
| App signing certificate SHA-256 `3B:38:62:68:B2:0A:14:DD:38:AA:B6:52:41:9E:6B:70:32:86:3F:9E:09:E1:66:EA:98:50:8C:ED:A3:D8:A8:33` | `src/routes/[.]well-known.assetlinks[.]json.ts` in [slackwater.xyz](https://github.com/openwatersio/slackwater.xyz), served at <https://slackwater.xyz/.well-known/assetlinks.json> |
| Upload certificate SHA-256 `B4:9D:3A:6A:DC:1A:6D:78:47:35:C4:B2:5C:65:F1:EE:5D:94:66:B8:6E:EB:67:DB:AD:A2:FF:C6:18:CE:C4:58` | The upload key; `keytool -printcert -jarfile app-release.aab` on any `bundle` artifact of the [Play upload workflow](../.github/workflows/release.yml) prints it |
| Closed testing track `alpha` | Play's API name for the track the Console calls Closed testing; see [Run it by hand](releasing.md#run-it-by-hand) |
| Tester group [Slackwater Android testers](https://groups.google.com/g/slackwater-android-testers) | Added to the closed track's testers in #3 |

The yearly ID matches iOS. The lifetime ID does not: iOS sells `io.openwaters.slackwater.premium.lifetime.v2`. The stores don't share purchases, so the IDs need not match, but a Play product ID can never be reused once created, so check the two IDs above against the code before saving either product.

## Open items

These are mismatches or questions the code and the Console can't settle on their own. None of them blocks the Console steps, but each needs an answer before its issue closes.

- **The assetlinks.json fingerprint is unconfirmed.** slackwater.xyz serves `3B:38:…:A8:33`, and Google's Digital Asset Links service links that fingerprint to the package (part 3 step 2). It is not the upload certificate (`B4:9D:…:C4:58`), so it is not the most common mistake, but nobody has yet compared it with the **App signing key certificate** in the Console. Part 3 step 1 does. Until it passes, a build with `autoVerify` on must not reach testers: with a wrong fingerprint verification fails without any error, and links keep opening in the browser.
- **`/tides/maizuru` differs by Android version.** slackwater.xyz's `dynamic_app_link_components` keep `/tides/maizuru` on the web, so on Android 15 and later that link, which the app itself shares for the Maizuru Coast Guard gauge, opens in the browser. Only Android 15 and later read those rules, and a manifest pattern can't leave out one slug, so on older versions a verified build opens it in the app. Whether the site still needs the exclusion is a question for slackwater.xyz.
- **Family sharing.** iOS shares the yearly subscription with Family Sharing and not the lifetime purchase. Nothing in the Android code or the parity ledger decides whether Play's family library is on for either product. Leave it off until the owner decides.
- **Offers and trials.** The code sells only the yearly base plan. A free trial or introductory offer added in the Console would never be shown; the monthly free day is the app's own trial.
- **No Real-time developer notifications.** There is no Slackwater server, and the app checks purchases on the device only, so there is nothing to receive them. Leave **Monetize with Play → Monetization setup → Real-time developer notifications** empty. A lapse or refund reaches the app the next time it comes to the front.

## Before you start: an emulator that buys through Play

**No phone needed.** A Play Store emulator image signed in as a license tester can install the app from internal testing and buy through Play's test cards. Use your own AVD, not the one the team's device tests share: the tests clear and reinstall the app, and nothing should sign their emulator into a Google account.

```sh
sdkmanager --list | grep google_apis_playstore     # pick the newest image for your Mac's architecture
sdkmanager "system-images;android-<API>;google_apis_playstore;<arch>"
avdmanager create avd -n play-tester -k "system-images;android-<API>;google_apis_playstore;<arch>" -d pixel_8
emulator -avd play-tester
```

On the emulator, sign in to the Play Store with a tester account, accept the internal testing invitation at `https://play.google.com/apps/internaltest/…` (the link is on **Test and release → Testing → Internal testing → Testers**, under **How testers join your test**), and install Slackwater from the Play Store. A Play-installed build is signed with the app signing key, so the debug build has to be uninstalled first. Set `ANDROID_SERIAL` to this emulator's serial for any `adb` command below.

What this emulator can't stand in for: a real payment method, a handset's own Play Store version and caching, a phone vendor's browser and link handling, and anything [device-runbook.md](validation/device-runbook.md) lists under what the emulator cannot stand in for.

## Part 1. Premium products (#12)

All **no phone needed**.

### 1.1 Check the payments profile

Products need a merchant account. In the Console, choose **Settings → Payments profile** (from All apps, not inside Slackwater). Record that a payments profile is linked and its country. If none is, set one up first; Play holds products until it exists.

### 1.2 Agree the prices

Decide the yearly and lifetime prices with the owner before creating anything (#12: "Confirm price and product configuration with the account owner before release"). Record the base country price of each and whether the Console's converted prices are kept for other countries.

### 1.3 Create the yearly subscription

1. Open Slackwater, then **Monetize with Play → Products → Subscriptions → Create subscription**.
2. **Product ID:** `io.openwaters.slackwater.premium.yearly`. **Name:** Premium Yearly. Product IDs can't be changed or reused, so check it against the table above before saving.
3. Add the product's names in each app language. The [iOS product names](https://github.com/openwatersio/slackwater-ios/blob/96567d88e93baad6cee27ef533a1e99aa1a2f2a0/docs/appstore-metadata.md#localizations) are the source; Play's language codes differ from App Store Connect's (`es-ES`, `nl-NL`, `da-DK` and so on), and the descriptions mention the Watch and lock screen, which Android doesn't have. Drop those parts rather than translating new copy by hand.
4. **Add base plan.** **Base plan ID:** `yearly`. **Type:** Auto-renewing. **Billing period:** 1 year. Keep grace period and account hold at their defaults, and leave **Resubscribe** on. Set the price from 1.2. Don't add a prepaid base plan or any offer; the code would not sell them.
5. **Activate** the base plan.

Record: the product ID, base plan ID, billing period, base price and the date activated. Pass when the subscription and its base plan both show **Active**.

### 1.4 Create the lifetime product

1. **Monetize with Play → Products → One-time products → Create one-time product**.
2. **Product ID:** `io.openwaters.slackwater.premium.lifetime`. **Name:** Premium Lifetime, with the same language names as 1.3.
3. Add one purchase option: **Buy**, not rent. **Purchase option ID:** `buy`. Set the price from 1.2. The code reads Play's single default offer for this product (`oneTimePurchaseOfferDetails`), so add no discounted or pre-order offers.
4. Leave it non-consumable: the app acknowledges the purchase and never consumes it.
5. **Activate** the product.

Record: the product ID, purchase option ID, base price and the date activated. Pass when the product shows **Active**.

### 1.5 Add license testers

1. Find every internal tester: **Test and release → Testing → Internal testing → Testers**. Write down each email address, including those reached through a Google Group.
2. Go to **Settings → License testing** (from All apps). Add every one of those addresses, and set **License response** to `RESPOND_NORMALLY`.

Record: the list of license testers and that it covers every internal tester. Pass when no internal tester is missing: a tester who isn't a license tester is charged real money by a build that sells Premium ([Run it by hand](releasing.md#run-it-by-hand)).

## Part 2. License-tester purchase checks (#12)

**Needs a phone** for #12's evidence, which asks for a Play-distributed build on a handset. Rehearse the whole part now on the Play Store emulator; everything below works there, and any difference on the handset is the finding.

Start a build that sells Premium, from `main`:

```sh
gh workflow run release.yml --ref main -f track=internal -f premium=true
```

Its release in **Internal testing** is named with the version code, commit and "sells Premium". Wait for it to show as available to internal testers, then update Slackwater from the Play Store on the test device. Record the version code.

Open the Premium sheet from **Support Slackwater** at the bottom of the station list or in Settings. For each check, record what the sheet shows before and after, and the time.

| Check | Steps | Pass |
| --- | --- | --- |
| Plans and prices | Open the sheet. | Yearly and Lifetime both show, with the prices from 1.2 in the device's currency. |
| Yearly purchase | Buy Yearly with **Test card, always approves**. | The sheet thanks a supporter and hides the plans. Gated features unlock. In the Console, **Order management** lists the order as a test order and it is not refunded three days later (acknowledgement). |
| Renewal | Leave the yearly test subscription running. License-tester subscriptions renew on a shortened schedule. | Premium stays on through at least two renewals. |
| Lapse | In the Play Store, **Payments and subscriptions → Subscriptions**, cancel Slackwater. Wait for the test subscription to end, then bring Slackwater to the front. | Premium ends on that return; stored settings stay. |
| Lifetime purchase | On a second tester account, or after the lapse, buy Lifetime with **Test card, always approves**. | As for Yearly. |
| Pending payment | On a tester account that owns nothing, buy Lifetime with **Slow test card, approves after a few minutes**. Close Slackwater before the card approves. | Nothing unlocks while pending. After it approves, Premium is on the next time Slackwater opens, and the order is acknowledged (not refunded after three days) even if the app was not opened in between, because the app checks twice a day while a payment is pending. |
| Declined pending | Repeat with **Slow test card, declines after a few minutes**. | Nothing unlocks, before or after. |
| Restore on a fresh install | Uninstall Slackwater, install it again from the Play Store and tap **Restore purchase**. | Premium returns. |
| Refund | In **Order management**, open the lifetime test order and refund it, choosing to remove the entitlement. Bring Slackwater to the front. | Premium ends on that return. |
| Play Store cache ([#141](https://github.com/openwatersio/slackwater-android/pull/141)) | With Premium owned, close Slackwater. **Settings → Apps → Google Play Store → Storage → Clear storage**. Open Slackwater. | Premium survives. If it is cleared, record it on #12: Play answered "nothing owned" from an empty cache, and the code needs a change. |

When the checks are done, replace the build that sells Premium with an ordinary one, rather than waiting for the nightly:

```sh
gh workflow run release.yml --ref main -f track=internal
```

Pass when every row passes on a handset. What the emulator rehearsal can't stand in for: the Play Store app's caching on a real device, which the cache row depends on most; a renewal or pending payment that clears while the handset sleeps under its vendor's battery rules; and a non-test payment method.

## Part 3. Verified station links (#13)

### 3.1 Confirm the signing certificate

**No phone needed.**

1. In the Console, open **Protected with Play → Play Store protection → Manage Play app signing** (the same page [Make the first upload by hand](releasing.md#2-make-the-first-upload-by-hand) uses).
2. Copy the SHA-256 fingerprint under **App signing key certificate**, not the one under **Upload key certificate**.
3. Compare it with what slackwater.xyz serves:

   ```sh
   curl -s https://slackwater.xyz/.well-known/assetlinks.json | jq -r '.[0].target | .package_name, .sha256_cert_fingerprints[]'
   ```

Record the Console's fingerprint. Pass when the package name is `io.openwaters.slackwater.android` and the fingerprints match. If they don't, open a pull request on slackwater.xyz that changes the fingerprint in `src/routes/[.]well-known.assetlinks[.]json.ts`, and repeat this step once it deploys. While on that page, the Console's **Digital Asset Links JSON** snippet for the app signing key is another way to read the same value.

### 3.2 Check Google's view of the file

**No phone needed.** Android's verifier reads the file through Google's Digital Asset Links service.

```sh
curl -s "https://digitalassetlinks.googleapis.com/v1/assetlinks:check?source.web.site=https://slackwater.xyz&relation=delegate_permission/common.handle_all_urls&target.android_app.package_name=io.openwaters.slackwater.android&target.android_app.certificate.sha256_fingerprint=<fingerprint from 3.1>"
```

Pass when the answer has `"linked": true`; a fingerprint the file doesn't list gets an answer with no `linked` field. The service caches the file for up to about an hour, so a fingerprint just changed on slackwater.xyz may need a wait. To see the statements and path rules Google holds, ask for the list:

```sh
curl -s "https://digitalassetlinks.googleapis.com/v1/statements:list?source.web.site=https://slackwater.xyz&relation=delegate_permission/common.handle_all_urls&return_relation_extensions=true"
```

### 3.3 Check the build carries autoVerify

**No phone needed.** The `https` `slackwater.xyz` filters in `app/src/main/AndroidManifest.xml` carry `android:autoVerify="true"`; the `slackwater://station` filter is separate and unverified. Merge that change only after 3.1 passes, so no build verifies against a wrong certificate. The nightly uploads it to internal testing once it merges; record the version code of the first internal build that has it.

Which pages a verified build takes depends on the Android version:

| Android | Rule | Station pages | Index, country and place pages |
| --- | --- | --- | --- |
| 15 and later | slackwater.xyz's `dynamic_app_link_components`, inside what the manifest claims | App | Browser |
| 12 to 14 | The `StationLinks` alias: a first segment of three characters or more under `/tides/` or `/currents/` | App | Browser |
| 8 to 11 | The `StationLinksByPrefix` alias: everything under `/tides/` and `/currents/` | App | The app opens, then hands the link to the browser and closes |

On every version the app hands a slackwater.xyz link it can't open, such as a station newer than its bundled catalog, to the browser the same way. It names the browser's package, so a verified build is not handed its own link back, and shows its invalid-link message only when the device has no browser.

### 3.4 Verify on a Play-signed build

**Needs a phone** for #13's evidence. Rehearse on the Play Store emulator (API 31 or later, for the commands below): install the internal build that carries 3.3 from the Play Store. Without the Play Store, **Test and release → App bundle explorer**, the release's **Downloads** tab, **Signed, universal APK** gives an APK signed with the app signing key that `adb install` puts on any emulator.

```sh
pkg=io.openwaters.slackwater.android
adb shell pm verify-app-links --re-verify $pkg
sleep 20
adb shell pm get-app-links $pkg
adb shell am start -W -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d https://slackwater.xyz/tides/friday-harbor
adb shell am start -W -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d https://slackwater.xyz/currents/flat-point
adb shell am start -W -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d https://slackwater.xyz/tides/us
```

Also tap a station link from another app (a note or a message to yourself), and check **Settings → Apps → Slackwater → Open by default**.

Record: the `get-app-links` output, which app each link opened in, the Android version, and the version code. Pass when `get-app-links` shows `slackwater.xyz: verified`, both station links open straight into the station in Slackwater with no chooser, **Open by default** lists slackwater.xyz as verified, and `/tides/us` ends in the browser as the table in 3.3 says for the Android version. A build installed with `adb install` of the debug or a locally signed APK fails verification by design, since neither is signed with the app signing key: `get-app-links` lists that build's own signature and an unverified state for slackwater.xyz, and its links open in the browser. The state is the device verifier's own error code; the API 37 Google APIs emulator reports `slackwater.xyz: 1024`.

The commands above need Android 12. The widest claim is on Android 8 to 11, so run the check there too, on a handset or an API 26 to 30 emulator with the signed universal APK:

```sh
adb shell dumpsys package domain-preferred-apps | grep -A3 "Package: $pkg"
adb shell am start -W -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d https://slackwater.xyz/tides/friday-harbor
adb shell am start -W -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d https://slackwater.xyz/tides/us/
```

Pass when the status for slackwater.xyz is `always`, the station link opens the station with no chooser, and `/tides/us/` ends on the country page in the browser with no Slackwater entry for it left in Recents.

The Console's **Grow users → Deep links** page also reports which web links the latest release handles and whether its domain verifies; record its status for slackwater.xyz.

What the emulator can't stand in for: a phone vendor's own link handling and default browser, and Play's install on real hardware.

## Part 4. Closed testing release (#17)

**No phone needed** for the Console steps. #17's other remaining items gate this part, and several need a phone: the #9 download checks ([canadian-device-runbook.md](validation/canadian-device-runbook.md)), the #27 accessibility and performance evidence ([device-runbook.md](validation/device-runbook.md)), parts 2 and 3 above or their disposition, and the listing, Data safety and policy checks. Work through #17's checklist first; this part is its last two items.

1. **Choose the candidate.** In **Test and release → Testing → Internal testing → Releases**, pick an ordinary nightly, never one whose name ends in "sells Premium". Record its release name, which holds the version code and commit, such as `26112637 (59b0459)`, and download the signed bundle from that run's `bundle` artifact if it is still kept. Check that Android CI passed on that commit, and that the commit has `scripts/check-notices.mjs`: a build from before that check can carry notices that lack a vendored license, as the [release-candidate audit](validation/release-candidate.md#before-promoting-a-build) found. Check that the candidate's manifest declares the Slackwater adaptive launcher icon.
2. **Check the closed track.** Open **Test and release → Testing → Closed testing**, then the track (Alpha). Record any draft or staged release. Promoting or uploading replaces the track's releases, so decide what happens to one before going on.
3. **Check the testers.** On the track's **Testers** tab, the [Slackwater Android testers](https://groups.google.com/g/slackwater-android-testers) group is listed and **Countries / regions** covers where testers are.
4. **Check the listing.** The workflow uploads bundles and never changes the store listing. Open **Grow users → Store presence → Main store listing** and compare the title, short description and full description with `store/play-listing.json`, paragraph by paragraph. A candidate that does not sell Premium takes the paragraph that says Premium is not yet on sale, not the one under `premiumOnSale`. In **Graphics**, use the app icon and feature graphic from [`store/graphics`](../store/graphics/) on the candidate's commit. Preview the listing and save any change for review with the release.
5. **Promote.** Back in internal testing, open the candidate's release and choose **Promote release → Closed testing (Alpha)**. Add release notes in en-US and any other listing language. Review the release and save. (The alternative is `gh workflow run release.yml --ref main -f track=alpha`, which builds the head of `main` as a new candidate, not the one recorded in step 1.)
6. **Send for review.** Open **Publishing overview** and send the changes for review. If managed publishing is on, publish once review passes.

Record: the candidate, its commit and version code, the commit the listing copy and graphics were checked against, what the closed track held before, and the date sent for review. Pass when the closed track shows the release as in review and then available to testers, with the recorded version code.

## Part 5. Invite the testers (#123)

**No phone needed** to post; the install check that follows is easiest on a phone but the Play Store emulator works.

1. Once the part 4 release is in review, open the closed track's **Testers** tab and copy the opt-in link under **How testers join your test**. It has the form `https://play.google.com/apps/testing/io.openwaters.slackwater.android`.
2. Post it to [Slackwater Android testers](https://groups.google.com/g/slackwater-android-testers): what the build is for, that it is a closed test, the link, and that the app appears in the Play Store once the build clears review.
3. Open the link signed in as a group member, accept, and install once the build is available.
4. Once that install shows the part 4 version code, pin the post in [Closed testing with the tester group](validation/tester-group.md#the-pinned-post) with the link filled in.

Record: the post's link and date, and the opt-in and install result for the test account. Pass when a group member can opt in and install the closed build from the Play Store. Check the group's settings against the table in the [tester group guide](validation/tester-group.md#setting-up-the-group-and-the-track). Then collect testers' opt-in, install and upgrade results on #17, as its last item asks.

## Turning Premium on for release (#12)

**No phone needed.** Once parts 1 and 2 pass and the owner approves the prices, release builds can sell Premium. That is an app change for its own pull request, in several places that have to move together:

- `premiumEnabled` defaults to `false` for release and benchmark builds in `defaultConfig` in `app/build.gradle.kts`.
- The Play upload workflow passes `-PpremiumEnabled` on every build, `false` unless a run asks for `premium=true`, so the Gradle default alone changes nothing a nightly uploads. It also keeps a build that sells Premium on internal testing and names its release "sells Premium"; both rules go when every build sells it.
- `store/play-listing.json` swaps its "not yet on sale" paragraph for the one under `premiumOnSale`, which no script does; `scripts/listing.test.mjs` checks only that the description holds one of the two. Change the Console's listing in the same release (part 4 step 4), and settle the Data safety answers for Play Billing; the [release-candidate audit](validation/release-candidate.md#data-safety) lists what changes.
- The Android workflow's "Verify Premium links are disabled in shipping variants" step, in both build jobs, fails once the release manifest enables `PremiumLinkActivity`.
- [Contributing](../CONTRIBUTING.md#releasing) and [Run it by hand](releasing.md#run-it-by-hand) both say release builds do not sell Premium.

Until then, keep the closed candidate an ordinary build, as #17 asks.
