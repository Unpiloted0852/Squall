#!/usr/bin/env bash
# Build a signed release APK and publish it as a GitHub Release, which the app's updater picks up.
#   ./release.sh 1.0.1 "What changed"
# Needs: gh logged in, and the release key settings in ~/.gradle/gradle.properties.
set -euo pipefail
cd "$(dirname "$0")"

VERSION="${1:?usage: ./release.sh X.Y.Z \"release notes\"}"
NOTES="${2:-}"
[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "version must look like 1.2.3"; exit 1; }
grep -q '^SQUALL_STORE_FILE=' ~/.gradle/gradle.properties || { echo "release key not configured"; exit 1; }
[[ -z "$(git status --porcelain)" ]] || { echo "commit or stash changes first"; exit 1; }

IFS=. read -r MAJ MIN PAT <<< "$VERSION"
printf 'VERSION_NAME=%s\nVERSION_CODE=%d\n' "$VERSION" $((MAJ * 10000 + MIN * 100 + PAT)) > version.properties
./gradlew -q clean assembleGithubRelease
APK="app/build/outputs/apk/github/release/app-github-release.apk"
OUT="app/build/Squall-v$VERSION.apk"
cp "$APK" "$OUT"

if ! git diff --quiet version.properties; then
  git add version.properties
  git commit -q -m "Release v$VERSION"
fi
git tag "v$VERSION"
git push -q origin HEAD "v$VERSION"
gh release create "v$VERSION" "$OUT" --repo Unpiloted0852/Squall --title "Squall Radar v$VERSION" --notes "${NOTES:-Squall Radar v$VERSION}"
echo "Published v$VERSION"
