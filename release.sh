#!/bin/sh
# Build the signed release APK and publish it as a GitHub pre-release.
# Usage: ./release.sh            (uses versionName from app/build.gradle.kts)
# Needs keystore.properties (outside git) for a stable signing key.
set -eu
cd "$(dirname "$0")"
ver=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
tag="v$ver"
[ -f keystore.properties ] || { echo "keystore.properties missing" >&2; exit 1; }
# (daemon is built by the Gradle preBuild hook)
./gradlew --no-daemon -q clean assembleRelease
mkdir -p dist
apk="dist/undertow-$ver.apk"
cp app/build/outputs/apk/release/app-release.apk "$apk"
(cd dist && sha256sum "undertow-$ver.apk" > "undertow-$ver.apk.sha256")
git push origin HEAD --tags
gh release create "$tag" "$apk" "$apk.sha256" --prerelease --target "$(git rev-parse HEAD)" \
    --title "Undertow $ver" --notes-file "${NOTES:-/dev/null}"
