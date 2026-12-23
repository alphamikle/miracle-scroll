# Miracle Scroll Community

An offline long screenshot editor for Android 11 and later. Capture a scrolling page, combine overlapping images in any order or import a recording. Crop, remove sections, edit recognized text and export a scrolling video.

[Website](https://miraclescroll.app/) · [Download APK](https://github.com/alphamikle/miracle-scroll/releases/latest) · [Report an issue](https://github.com/alphamikle/miracle-scroll/issues)

## Install

Releases from 1.0.4 onward require a 64-bit ARM device (arm64-v8a) with Android 11 or later. All features are included from the first launch. The Community edition has no billing library, ads, sign-in or Internet permission. Watermarks are optional and off by default. Its package ID is `app.miraclescroll`. It can coexist with the Google Play edition. Their settings, permissions and galleries are independent.

Use the signed APK from Releases or [add our developer-run repository to F-Droid](https://fdroid.link/#https://miraclescroll.app/fdroid/repo?fingerprint=D9761092ECD68CD7163BDE21C2A6B661A6F81A1C5B5FE6EF99B398E09895874C). The developer repository is separate from the main F-Droid catalog.

The APK signing certificate SHA-256 is `3116ae8f71f6c7bb04942ead21d71a326742d5bdc0ec72b3421d350e82123a25`.

## Privacy

Importing files works without enabling a service. For live capture, follow the setup instructions and start from the notification or Quick Settings tile. The Accessibility Service uses interaction events to find the scroll area, takes screenshots and performs scroll gestures on request. It can retain visible text and positions privately on your device for editing. Android overlay permission enables capture controls. You can disable both in Android Settings. [Privacy policy](https://miraclescroll.app/privacy/)

## Build

Community uses the shared Kotlin Multiplatform engine and an offline provider. Use JDK 17, Android SDK 36, NDK 28.2.13676358, CMake 3.22.1 and the Gradle wrapper. Set ANDROID_HOME to the SDK directory.

```sh
./gradlew :core:jvmTest :app:assembleRelease :app:testReleaseUnitTest :app:lintVitalRelease
```

The unsigned APK is in `app/build/outputs/apk/release/`. For development use `./gradlew :app:assembleDebug`. Run `./gradlew :app:connectedDebugAndroidTest` on a clean test emulator. The instrumentation suite checks first-launch access, watermark customization and the absence of network, billing and ad ID permissions.

## License

Copyright (c) 2026 Mike Alfa (Indieloper)

The original code and artwork are licensed under the [PolyForm Strict License 1.0.0](LICENSE). Third-party components retain their own licenses. See [OCR model provenance and hashes](app/src/main/assets/ocr/NOTICE.txt), [Apache 2.0](app/src/main/assets/ocr/Apache-2.0.txt), [ONNX Runtime](app/src/main/assets/ocr/ONNXRuntime-LICENSE.txt), [third-party notices](app/src/main/assets/ocr/ONNXRuntime-ThirdPartyNotices.txt) and [Instrument Serif](app/src/main/assets/instrument-serif-OFL.txt). The Alpine scenes are illustrations created with generative tools. The screenshots show a fictional travel journal.
