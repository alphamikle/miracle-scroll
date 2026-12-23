# Miracle Scroll

The default Android build is Community. The same repository also builds the Play edition and the iPhone app. Each distribution selects exactly one provider. All processing happens locally.

| Target | Provider | Identifier |
| --- | --- | --- |
| Community | premium/community | app.miraclescroll |
| Google Play | premium/google-play | com.indieloper.miraclescroll |
| iPhone | premium/app-store | app.miraclescroll.ios |

The shared Kotlin module is in `core/src/commonMain`. It contains overlap and seam selection, sample alignment, recording reconstruction, fixed panel detection, text ink sampling and restoration, row geometry, video timing and access rules. Platform adapters own pixel storage, codecs, OCR, font rendering, purchases and the UI. Extend `AccessPolicy` when adding a paid capability. Enforce it where the operation runs as well as where the user starts it.

In the free editions a session accepts five captured frames on Android, up to five screenshots per import or one recording of up to 5,000,000 microseconds. For a live iPhone capture the recording limit applies to the selected portion. Compare each oriented source image's height in pixels to floor(3 × the display's longer dimension / 2). The limit is inclusive. Automatic scrolling is available on Android. Lifetime access also unlocks editing text, removing sections, scrolling video export and custom watermarks. Technical memory and codec constraints still apply. Community includes all features offline.

## Import performance

Time local imports from selection through publication. Include inspection, sorting, any fallback, pixel reconstruction, watermarking and PNG encoding. Exclude human review time. Compare release configurations with the same access tier and output settings on each phone. Compare decoded pixels rather than encoded bytes when checking different compression implementations.

Automatic screenshot imports reuse work from the review step. Android validates the encoded PNG before reading cached pixels. iOS verifies the version of each privately staged file. Pixel caches use anonymous temporary files, capped at 192 MiB per batch and subject to free space checks. Manual reorder invalidates automatic analysis. Parallel screenshot matching retains the sequential graph order and checks conflicting joins.

Android reads eligible unrotated YUV 4:2:0 frames directly through the ARM64 library built from `app/src/main/cpp`. The decoder keeps ownership of all image planes. Only immutable samples enter a bounded, ordered analysis queue. Rotated frames retain the Kotlin conversion path. Full-width windows without fades can write directly to the output raster. Crossfades and split patches retain ordered staging.

Check `RecordingMatchingTest`, `RawScreenshotMatchingTest`, `ImportPngTest`, `FramePixelsTest` and the iOS `MediaTests` when changing the fast paths. Include transparency, interrupted imports, color conversion, duplicate pages and very tall outputs.

## Long recording imports

Recording duration is an access rule. Unlocked imports have no application duration limit. A video still needs a continuous chain of identifiable overlapping frames. The per-frame decoder guard accepts up to 10,000,000 pixels with each dimension between 96 and 8192 pixels.

The shared `RecordingStream` matches every decoded frame and journals displacements and selected patches one window at a time. A verified frame anchors consecutive windows. The replay pass consumes presentation timestamps in order, reusing a boundary frame when required. Signed origins support upward scrolling. A return journey only replaces pixels at an extended end of the document.

Both platforms use 64-bit file offsets. Budget approximately four temporary bytes per output pixel, plus the source, journal, working strips and encoded output. The iPhone library also stores independently decodable 1024-row tiles for large results. Android uses a bounded PNG row cache and can restart inflation on backward seeks. The final artifact is one non-interlaced RGB PNG. Storage and the PNG dimension limit apply. Other apps may impose lower limits. Failed or cancelled imports must not publish partial files.

Small Android imports can still use the existing bitmap renderer. The iPhone detail screen uses tiles above 32,768 rows or 48 Mi pixels. Android chooses the bounded bitmap path for screenshots within 32 million pixels, 32 MiB encoded, 16,384 columns and 131,072 rows. Larger app-generated RGB8 or RGBA8 PNGs use streaming for gallery editing and MP4 export. Keep the editor preview sampled, load only the visible tiles and OCR region, and write retained rows with text patches directly to the new PNG. Video export reuses a bounded row cache for overlapping viewports. Both tools validate the actual PNG header independently of MediaStore metadata.

Regression suites include `RecordingStreamTest` in the shared module and Android instrumented tests, Android `RecordingFadeBlendTest`, and iPhone `MediaTests`. Exercise forward and reverse recordings, fixed toolbars, shared timestamps, a recovered jump, cancellation while writing, and viewing a result that exceeds the old bitmap limit.

## Android

Use JDK 17, Android SDK 36, NDK 28.2.13676358 and CMake 3.22.1. Set ANDROID_HOME and use the Gradle wrapper. Products share Gradle task names and output locations. Save each APK before switching products.

```sh
./gradlew :core:jvmTest :app:testDebugUnitTest :app:assembleRelease :app:lintVitalRelease
./gradlew -Pstore=play :app:testDebugUnitTest :app:assembleRelease :app:lintVitalRelease
./gradlew -Pisolated=true :app:connectedDebugAndroidTest
./gradlew -Pisolated=true -Pstore=play :app:connectedDebugAndroidTest
```

The isolated Debug application ID ends in `.portcheck`. Use a clean ARM64 test profile. Play uses the existing non-consumable product `premium_lifetime`. Production signing, product setup and distribution are external to this checkout.

## iPhone

Open `iosApp/MiracleScroll.xcodeproj` on an Apple silicon Mac. Use the MiracleScroll scheme and iOS 17 or later. Xcode calls `build-core.sh` before Swift compilation. Set JAVA_HOME to a JDK 17 installation or make it discoverable through java_home. Select a development team and assign `group.app.miraclescroll.shared` to the app, `ImportShare`, and `Broadcast` identifiers before signing for a phone. Release requests the Screen Recording entitlement for ScreenCaptureKit. For an iOS 27 Debug device build, set `MIRACLE_SCROLL_APP_ENTITLEMENTS=ScreenCapture.entitlements` and use a profile that grants `com.apple.developer.screen-recording`. A ReplayKit Debug build uses the App Group without the iOS 27 entitlement. The simulator Debug entitlement is excluded from device and Release builds.

```sh
./gradlew :core:iosSimulatorArm64Test
xcodebuild -project iosApp/MiracleScroll.xcodeproj -scheme MiracleScroll \
  -destination 'platform=iOS Simulator,name=iPhone 17 Pro' -parallel-testing-enabled NO test
xcodebuild -project iosApp/MiracleScroll.xcodeproj -scheme MiracleScroll \
  -configuration Release -destination 'generic/platform=iOS' CODE_SIGNING_ALLOWED=NO build
```

The separate MiracleScroll Local scheme points to a local StoreKit catalog. It uses a simulated USD price. Production reads localized offers from the App Store. Configure `premium_lifetime` as a non-consumable in App Store Connect. StoreKit tests clear only simulated transactions.

Select overlapping screenshots in Photos or Files. Review the suggested order and use the arrows to correct it. Alternatively choose a screen recording. You can also send a selection through the share extension and open the app to review it. The library keeps local copies. Use the detail menu to export to Photos or make a scrolling video. Editing saves a new file. Deleting a creation removes its private editable source as well.

To verify live capture, tap **Capture Scroll**, confirm in the system picker, switch to a scrolling page, scroll, and stop from the system indicator. Return to Miracle Scroll and trim away the app switch and stop controls. Create the screenshot and verify that only the selected scroll is visible. Also test cancelling the system picker and creating a second capture. ReplayKit runs on iOS 17–26. ScreenCaptureKit requires a physical iPhone with iOS 27 or later. The simulator can exercise review and stitching with recorded fixtures.

## Source distribution

```sh
./scripts/community-source.sh HEAD > miracle-scroll-community.zip
```

This command archives selected paths from the requested Git commit, excluding the iPhone app, both commercial providers, signing material and local build outputs. Distribute this archive or its contents for a Community-only source release. The full branch includes commercial code.
