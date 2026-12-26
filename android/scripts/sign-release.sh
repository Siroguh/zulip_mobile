#!/usr/bin/env bash
# Sign an already reviewed local build. Never build, fetch approvals or publish here.
set -euo pipefail
umask 077
export LC_ALL=C.UTF-8
unset CLASSPATH JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS
cd -P -- "$(dirname -- "$(realpath -e -- "$0")")/.."
repo=$(realpath ..)

fail() {
    echo "sign-release: $1" >&2
    exit 1
}

[[ $# == 1 && $1 =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail 'Usage: scripts/sign-release.sh vMAJOR.MINOR.PATCH'
tag=$1
name="Zurill-${tag#v}.apk"

external() {
    local path=${!1:-}
    [[ $path == /* && $path != "$repo"/* && $path != *[[:cntrl:]]* ]] || fail "$1 must be an absolute path outside the repository"
    path=$(realpath -e -- "$path") || fail "Cannot resolve $1"
    [[ $path != "$repo" && $path != "$repo"/* ]] || fail "$1 resolves inside the repository"
    if [[ $2 == directory ]]; then
        [[ -d $path && -w $path && -O $path ]] || fail "$1 must be an existing writable directory you own"
    else
        [[ -f $path && -s $path && -r $path ]] || fail "$1 must be a readable, nonempty file"
    fi
    local mode
    mode=$(stat -c %a -- "$path")
    (( (8#$mode & 022) == 0 )) || fail "$1 must not be writable by group or others"
    if [[ $2 == secret || $2 == directory ]]; then
        (( (8#$mode & 077) == 0 )) || fail "$1 must be private (owner access only)"
    fi
    printf '%s\n' "$path"
}

publisher=$(external ZURILL_PUBLISHER public)
[[ $publisher == *.properties ]] || fail 'ZURILL_PUBLISHER must be a .properties file'
approval=$(external ZURILL_APPROVAL public)
out=$(external ZURILL_OUTPUT_DIR directory)
[[ ! -e $out/$tag && ! -L $out/$tag ]] || fail "Output for $tag already exists"

if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
java_version=$(java --version)
[[ $java_version =~ ^(openjdk|java)\ 17[.[:space:]] ]] || fail 'Use JDK 17'
sdk=${ANDROID_HOME:-}
if [[ -z $sdk && -f local.properties ]]; then sdk=$(sed -n 's/^sdk.dir=//p' local.properties); fi
tools="$sdk/build-tools/36.0.0"
for tool in aapt2 zipalign apksigner; do
    [[ $sdk == /* && -x $tools/$tool ]] || fail 'Set ANDROID_HOME to an SDK with Build Tools 36.0.0'
done

# Check and sign the same private snapshot, even if a concurrent build replaces its outputs.
work=$(mktemp -d -- "$out/.sign-$tag.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
trap 'exit 1' HUP INT TERM
artifacts="$work/release/artifacts"
mkdir -p "$artifacts" "$work/release/private"
apk="$work/app-release-unsigned.apk"
mapping="$work/release/private/mapping.txt"
cp app/build/outputs/apk/release/app-release-unsigned.apk "$apk"
cp app/build/outputs/mapping/release/mapping.txt "$mapping"
cp -- "$publisher" "$work/publisher.properties"
ZURILL_PUBLISHER="$work/publisher.properties"

# Parse the record as data, never shell syntax. References identify written decisions;
# their authenticity and scope must be established by the signing custodian.
pin=$(python3 -I - "$approval" "$tag" "$ZURILL_PUBLISHER" "$apk" "$mapping" <<'PY'
import hashlib
from pathlib import Path
import re
import sys
from zipfile import ZipFile

approval, tag, publisher, apk, mapping = sys.argv[1:]
refs = {'ownershipRef', 'trademarkRef', 'distributionRef', 'hostedServicesRef',
        'privacyRef', 'termsRef', 'taxStoreRef', 'signingCustodyRef'}
required = refs | {'tag', 'publisherSha256', 'unsignedApkSha256', 'certificateSha256'}
try:
    record = Path(approval).read_bytes().decode('ascii')
    config = Path(publisher).read_bytes()
    config.decode('utf-8')
except UnicodeDecodeError:
    sys.exit('Expected ASCII approval and UTF-8 publisher configuration')
fields = {}
for line in record.removesuffix('\n').split('\n'):
    key, sep, value = line.partition('=')
    if key not in required or key in fields or not sep or not value:
        sys.exit('Invalid, duplicate or empty approval field')
    fields[key] = value
if fields.keys() != required or fields['tag'] != tag:
    sys.exit('Incomplete approval or wrong release tag')
for key in refs:
    ref = fields[key]
    if not (re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._:/-]{2,199}', ref)
            and re.search('[A-Za-z]', ref) and re.search('[0-9]', ref)):
        sys.exit(f'{key} requires a written authorization record ID')
if hashlib.sha256(config).hexdigest() != fields['publisherSha256']:
    sys.exit('Publisher configuration differs from the reviewed file')
if Path(apk).stat().st_size > 50 * 1024 * 1024:
    sys.exit('Unsigned APK exceeds 50 MiB')
if hashlib.sha256(Path(apk).read_bytes()).hexdigest() != fields['unsignedApkSha256']:
    sys.exit('Unsigned APK differs from the reviewed file')
pin = fields['certificateSha256']
if not re.fullmatch('[a-f0-9]{64}', pin) or pin == 'ea3a7174a45e058975a2e3f8430a5873de8884c562a4ed75cf5670949927ce53':
    sys.exit('Invalid certificate pin or known debug certificate')

with open(apk, 'rb') as raw, ZipFile(raw) as archive:
    names = archive.namelist()
    if len(names) != len(set(names)):
        sys.exit('Duplicate APK entries')
    # JAR signatures and the v2+ signing block must both be absent.
    raw.seek(archive.start_dir - 16)
    if raw.read(16) == b'APK Sig Block 42' or any(re.fullmatch(
            r'META-INF/(MANIFEST\.MF|.*\.(SF|RSA|DSA|EC)|SIG-.*)', name, re.I) for name in names):
        sys.exit('Expected an unsigned APK')
    # R8 embeds the map ID in DEX and hashes the mapping body after pg_map_hash.
    with open(mapping, 'rb') as stream:
        map_id = expected = None
        for line in stream:
            if not line.startswith(b'# '):
                break
            if line.startswith(b'# pg_map_id: '):
                map_id = re.fullmatch(rb'# pg_map_id: ([0-9a-f]+)\n', line)
            if line.startswith(b'# pg_map_hash: '):
                expected = line
                break
        if not map_id or b'"pg-map-id":"' + map_id[1] + b'"' not in archive.read('classes.dex'):
            sys.exit('R8 mapping does not match the reviewed APK')
        digest = hashlib.sha256()
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
        if expected != b'# pg_map_hash: SHA-256 ' + digest.hexdigest().encode() + b'\n':
            sys.exit('Invalid R8 mapping hash')
print(pin)
PY
)

badging=$("$tools/aapt2" dump badging "$apk")
package="^package: name='chat\.zurill\.android' versionCode='[1-9][0-9]*' versionName='([0-9.]+)'"
[[ $badging =~ $package && ${BASH_REMATCH[1]} == "${tag#v}" && $badging != *application-debuggable* ]] ||
    fail "Unexpected package, version or debuggable APK for $tag"
"$tools/zipalign" -c -P 16 4 "$apk"
java scripts/CheckRelease.java "$apk" ../shared/fixtures
java scripts/CheckPublisher.java "$apk" "$ZURILL_PUBLISHER"

# Verify the selected certificate before asking apksigner to use the private key.
store=$(external ZURILL_KEYSTORE secret)
store_pass=$(external ZURILL_STORE_PASSWORD_FILE secret)
key_pass=$store_pass
if [[ -n ${ZURILL_KEY_PASSWORD_FILE:-} ]]; then key_pass=$(external ZURILL_KEY_PASSWORD_FILE secret); fi
[[ ${ZURILL_KEY_ALIAS:-} =~ ^[[:alnum:]][[:alnum:]_.-]*$ ]] || fail 'Invalid or missing ZURILL_KEY_ALIAS'
keytool -exportcert -keystore "$store" -alias "$ZURILL_KEY_ALIAS" -storepass:file "$store_pass" \
    > "$work/cert.der" </dev/null
digest=$(sha256sum < "$work/cert.der")
[[ ${digest%% *} == "$pin" ]] || fail 'Keystore certificate does not match the approval'
cert=$(keytool -printcert -file "$work/cert.der")
[[ ! ${cert,,} =~ android[[:space:]]*debug ]] || fail 'Android Debug certificate refused'

# Use separate sources even when the passwords are identical: apksigner consumes
# successive lines when given the same file twice.
signed="$artifacts/$name"
"$tools/apksigner" sign --ks "$store" --ks-key-alias "$ZURILL_KEY_ALIAS" \
    --ks-pass "file:$store_pass" --key-pass stdin --debuggable-apk-permitted false \
    --v4-signing-enabled false --out "$signed" "$apk" < "$key_pass"
verified=$("$tools/apksigner" verify --verbose --print-certs -Werr "$signed")
[[ ! ${verified,,} =~ android[[:space:]]*debug ]] || fail 'Android Debug signer refused'
grep -Fxq 'Number of signers: 1' <<< "$verified" || fail 'Expected exactly one signer'
grep -Fxq "Signer #1 certificate SHA-256 digest: $pin" <<< "$verified" || fail 'Signed APK certificate mismatch'
"$tools/zipalign" -c -P 16 4 "$signed"
size=$(stat -c %s -- "$signed")
(( size <= 50 * 1024 * 1024 )) || fail 'Signed APK exceeds 50 MiB'
(
    cd "$artifacts"
    sha256sum "$name" > "$name.sha256"
    sha256sum --check --status "$name.sha256"
)

# Commit both files and the separate private mapping together, without overwriting a tag.
mv -Tn -- "$work/release" "$out/$tag"
[[ ! -e $work/release ]] || fail "Output for $tag already exists"
echo "Verified $out/$tag/artifacts/$name and checksum. Keep $out/$tag/private/ confidential."
