# Miracle Scroll

The default Android build is Community. The same repository also builds the Play edition and the iPhone app. Each distribution selects exactly one provider. All processing happens locally.

| Target | Provider | Identifier |
| --- | --- | --- |
| Community | premium/community | app.miraclescroll |
| Google Play | premium/google-play | com.indieloper.miraclescroll |
| iPhone | premium/app-store | app.miraclescroll.ios |

The shared Kotlin module is in `core/src/commonMain`. It contains overlap and seam selection, sample alignment, recording reconstruction, fixed panel detection, text ink sampling and restoration, row geometry, video timing and access rules. Platform adapters own pixel storage, codecs, OCR, font rendering, purchases and the UI. Extend `AccessPolicy` when adding a paid capability. Enforce it where the operation runs as well as where the user starts it.

In the free editions a session accepts five captured frames on Android, up to five screenshots per import or one recording of up to 5,000,000 microseconds. Compare each oriented source image's height in pixels to floor(3 × the display's longer dimension / 2). The limit is inclusive. Capture and automatic scrolling exist only on Android. Lifetime access also unlocks editing text, removing sections, scrolling video export and custom watermarks. Technical memory and codec constraints still apply. Community includes all features offline.

## Android

Use JDK 17 and Android SDK 36. Set ANDROID_HOME and use the Gradle wrapper. Products share Gradle task names and output locations. Save each APK before switching products.

```sh
./gradlew :core:jvmTest :app:testDebugUnitTest :app:assembleRelease :app:lintVitalRelease
./gradlew -Pstore=play :app:testDebugUnitTest :app:assembleRelease :app:lintVitalRelease
./gradlew -Pisolated=true :app:connectedDebugAndroidTest
./gradlew -Pisolated=true -Pstore=play :app:connectedDebugAndroidTest
```

The isolated Debug application ID ends in `.portcheck`. Use a clean ARM64 test profile. Play uses the existing non-consumable product `premium_lifetime`. Production signing, product setup and distribution are external to this checkout.

## iPhone

Open `iosApp/MiracleScroll.xcodeproj` on an Apple silicon Mac. Use the MiracleScroll scheme and iOS 17 or later. Xcode calls `build-core.sh` before Swift compilation. Set JAVA_HOME to a JDK 17 installation or make it discoverable through java_home. The iPhone client and the share extension use the same App Group. Select a development team and register both identifiers and `group.app.miraclescroll.shared` before signing for a phone. The simulator Debug entitlement is excluded from device and Release builds.

```sh
./gradlew :core:iosSimulatorArm64Test
xcodebuild -project iosApp/MiracleScroll.xcodeproj -scheme MiracleScroll \
  -destination 'platform=iOS Simulator,name=iPhone 17 Pro' -parallel-testing-enabled NO test
xcodebuild -project iosApp/MiracleScroll.xcodeproj -scheme MiracleScroll \
  -configuration Release -destination 'generic/platform=iOS' CODE_SIGNING_ALLOWED=NO build
```

The separate MiracleScroll Local scheme points to a local StoreKit catalog. It uses a simulated USD price. Production reads localized offers from the App Store. Configure `premium_lifetime` as a non-consumable in App Store Connect. StoreKit tests clear only simulated transactions.

Select overlapping screenshots in Photos or Files. Review the suggested order and use the arrows to correct it. Alternatively choose a screen recording. You can also send a selection through the share extension and open the app to review it. The library keeps local copies. Use the detail menu to export to Photos or make a scrolling video. Editing saves a new file. Deleting a creation removes its private editable source as well.

## Source distribution

```sh
./scripts/community-source.sh HEAD > miracle-scroll-community.zip
```

This command archives selected paths from the requested Git commit, excluding the iPhone app, both commercial providers, signing material and local build outputs. Distribute this archive or its contents for a Community-only source release. The full branch includes commercial code.
