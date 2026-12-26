#!/usr/bin/env bash
# Exercise the exact signing check with synthetic ZIPs. No signing key or network required.
set -euo pipefail
cd "$(dirname "$0")/.."
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
javac -d "$temp" scripts/CheckPublisher.java
publisher() { java -cp "$temp" CheckPublisher "$@"; }
reject() {
    if publisher "$@" 2>/dev/null; then
        echo 'Invalid publisher input was accepted' >&2
        exit 1
    fi
}
config="$temp/public.properties"
cat > "$config" <<'EOF'
seller=Synthetic seller
rightsHolder=Synthetic publisher
country=España
address=Dirección de prueba
registration=Simulation only
supportEmail=support@publisher.invalid
privacyEmail=privacy@publisher.invalid
privacyUrl=https://publisher.invalid/privacy
EOF
archive() { jar cf "$temp/test.apk" -C "$temp" assets; }
publisher --generate "$temp/assets"
archive
reject "$temp/test.apk" "$config"
publisher --generate "$temp/assets" "$config"
archive
publisher "$temp/test.apk" "$config"
grep -q 'País: España' "$temp/assets/legal/es/privacy.txt"
grep -q 'Rights holder: Synthetic publisher' "$temp/assets/legal/en/terms.txt"
echo 'changed after approval' >> "$temp/assets/legal/es/services.txt"
archive
reject "$temp/test.apk" "$config"
sed 's/https:/http:/' "$config" > "$temp/insecure"
reject --generate "$temp/assets" "$temp/insecure"
sed '/^privacyEmail=/d' "$config" > "$temp/incomplete"
reject --generate "$temp/assets" "$temp/incomplete"
echo 'seller=Duplicate' >> "$config"
reject --generate "$temp/assets" "$config"
echo 'Publisher checks passed'
