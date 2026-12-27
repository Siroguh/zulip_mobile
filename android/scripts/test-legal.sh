#!/usr/bin/env bash
# Exercise the same generator and APK check as the build and signing scripts without an SDK or keys.
set -euo pipefail
cd "$(dirname "$0")/.."
temp=$(realpath "$(mktemp -d)")
trap 'rm -rf "$temp"' EXIT
javac -d "$temp" scripts/CheckRelease.java
mkdir "$temp/android"
cp -R legal "$temp/android/"
cp -P ../LICENSE "$temp/"
cd "$temp/android"

legal() { java -cp "$temp" CheckRelease "$@"; }
archive() { jar cf test.apk assets; }
reject() {
    if legal "$@" 2>/dev/null; then
        echo "Unexpectedly accepted $*" >&2
        exit 1
    fi
}

legal --generate-legal assets
for path in legal/{en,es}/{terms,services,privacy,sources}.txt; do
    cmp "$path" "assets/$path"
done
cmp ../LICENSE assets/licenses/Zurill.txt
archive
legal --check-legal test.apk
reject --generate-legal assets

for path in legal/en/terms.txt legal/es/services.txt licenses/Zurill.txt; do
    mv "assets/$path" original
    archive
    reject --check-legal test.apk
    { printf 'Unreviewed header\n\n'; cat original; } > "assets/$path"
    archive
    reject --check-legal test.apk
    mv original "assets/$path"
done
cp assets/legal/es/privacy.txt assets/legal/es/unknown.txt
archive
reject --check-legal test.apk
# Give two entries the same name in both ZIP headers without changing offsets or data.
LC_ALL=C sed 's@legal/es/unknown\.txt@legal/es/privacy.txt@g' test.apk > duplicate.apk
if legal --check-legal duplicate.apk 2>error; then exit 1; fi
grep -Fq 'unreviewed or duplicate assets/legal/es/privacy.txt' error
rm assets/legal/es/unknown.txt
archive
legal --check-legal test.apk

for path in legal/es/sources.txt ../LICENSE; do
    mv "$path" original
    reject --generate-legal missing
    printf ' \n\t' > "$path"
    reject --generate-legal blank
    printf '\xff' > "$path"
    reject --generate-legal malformed
    printf 'Updated\n' > "$path"
    reject --check-legal test.apk
    mv original "$path"
done
legal --check-legal test.apk
echo 'Legal asset checks passed'
