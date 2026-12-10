#!/usr/bin/env bash
# Build the signed Google Play bundle (.aab) for the version in version.properties.
#   ./release-play.sh
# Upload the bundle in Play Console. It doesn't tag, push or bump the version: run ./release.sh
# first when the GitHub build and the Play build should share a version.
# Needs: the release key settings in ~/.gradle/gradle.properties. With Play App Signing, this key
# is the upload key, and Google signs the copies that phones download.
set -euo pipefail
cd "$(dirname "$0")"

grep -q '^SQUALL_STORE_FILE=' ~/.gradle/gradle.properties || { echo "release key not configured"; exit 1; }
VERSION="$(sed -n 's/^VERSION_NAME=//p' version.properties)"
./gradlew -q clean bundlePlayRelease
AAB="app/build/outputs/bundle/playRelease/app-play-release.aab"
OUT="app/build/Squall-play-v$VERSION.aab"
cp "$AAB" "$OUT"
echo "Built $OUT"
