#!/bin/bash
# Tests, builds and publishes the version in app/build.gradle.kts. Usage: bash release.sh NOTES_FILE
set -euo pipefail
cd "$(dirname "$0")"
readonly SIGNER=2899b9f8527914b5c5f4421bfba0ba99bb92cde958ee5c97ec6f60e80554cc0d

notes="${1:?Usage: bash release.sh NOTES_FILE}"
[ -s "$notes" ] || { echo "$notes is empty." >&2; exit 1; }
[ -z "$(git status --porcelain)" ] || { echo "Commit your changes first." >&2; exit 1; }
git fetch -q origin
[ "$(git rev-parse HEAD)" = "$(git rev-parse '@{upstream}')" ] || { echo "Push first." >&2; exit 1; }
version="$(sed -n 's/.*gradleProperty("arrowVersion").getOrElse("\([0-9.]*\)").*/\1/p' app/build.gradle.kts)"
[ -n "$version" ] || { echo "No version found in app/build.gradle.kts." >&2; exit 1; }

./gradlew testDebugUnitTest assembleRelease
sdk="${ANDROID_HOME:-$(sed -n 's/^sdk.dir=//p' local.properties | sed 's/\\\(.\)/\1/g')}"
tools="$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)"
# Phones refuse an update signed with another key.
java -jar "$tools/lib/apksigner.jar" verify --print-certs app/build/outputs/apk/release/app-release.apk | grep -q "$SIGNER" ||
    { echo "This isn't signed with the release key." >&2; exit 1; }
mkdir -p build
cp app/build/outputs/apk/release/app-release.apk build/arrow.apk
gh release create "v$version" build/arrow.apk setup/Arrow-Setup.bat setup/setup.sh --target "$(git rev-parse HEAD)" --title "Arrow $version" --notes-file "$notes"
