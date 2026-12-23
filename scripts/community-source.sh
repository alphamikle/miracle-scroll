#!/bin/sh
# A source archive from a reviewed commit, independent of the working tree.
set -eu
cd "$(dirname "$0")/.."
revision=${1:-HEAD}
git archive --format=zip --prefix=miracle-scroll-community/ "$revision" -- \
  .gitignore LICENSE README.md app/src/main app/src/androidTest app/src/test \
  app/build.gradle.kts app/proguard-rules.pro core/src/commonMain core/src/commonTest core/src/iosMain core/src/jvmMain \
  core/build.gradle.kts premium/community artwork fastlane build.gradle.kts \
  gradle.properties gradle/libs.versions.toml gradle/wrapper gradlew gradlew.bat settings.gradle.kts
