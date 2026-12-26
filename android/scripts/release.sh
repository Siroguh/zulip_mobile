#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

tag=${1:?Usage: release.sh vMAJOR.MINOR.PATCH [--apk-only] [Gradle options]}
shift
if [[ ! $tag =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "Expected a release tag such as v0.1.1" >&2
    exit 1
fi

if [[ ${1:-} == --apk-only ]]; then
    shift
    ./gradlew :app:assembleRelease --exclude-task :app:lintVitalRelease "$@"
else
    bash scripts/test-publisher.sh
    scripts/check.sh :app:assembleRelease "$@"
fi
java scripts/CheckRelease.java app/build/outputs/apk/release/app-release-unsigned.apk ../shared/fixtures
cd app/build/outputs/apk/release
jq --exit-status --arg version "${tag#v}" '
    .applicationId == "chat.zurill.android" and .variantName == "release" and
    (.elements | length == 1) and .elements[0].versionName == $version and
    .elements[0].outputFile == "app-release-unsigned.apk"
' output-metadata.json >/dev/null || {
    echo "The release APK metadata does not match $tag" >&2
    exit 1
}
apk="Zurill-${tag#v}-unsigned.apk"
cp app-release-unsigned.apk "$apk"
if (( $(stat -c %s "$apk") > 50 * 1024 * 1024 )); then
    echo 'APK exceeds the Tangled artifact size limit' >&2
    exit 1
fi
sha256sum "$apk"
