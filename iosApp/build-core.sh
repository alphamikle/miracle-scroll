#!/bin/sh
set -eu
cd "$SRCROOT/.."
if [ -z "${JAVA_HOME:-}" ]; then
  export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
fi
case "$PLATFORM_NAME" in
  iphonesimulator) target=IosSimulatorArm64 ;;
  iphoneos) target=IosArm64 ;;
  *) exit 1 ;;
esac
./gradlew -PcoreOnly=true --max-workers 4 ":core:link${CONFIGURATION}Framework${target}"
