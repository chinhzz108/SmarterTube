#!/usr/bin/env bash
set -euo pipefail

if [ "${1:-}" = "cleanup" ]; then
    rm -f tubetube-release.jks keystore.properties
    exit 0
fi

: "${KEYSTORE_B64:?Missing TUBETUBE_KEYSTORE_BASE64 secret}"
: "${STORE_PASS:?Missing TUBETUBE_STORE_PASSWORD secret}"
: "${KEY_ALIAS:?Missing TUBETUBE_KEY_ALIAS secret}"
: "${KEY_PASS:?Missing TUBETUBE_KEY_PASSWORD secret}"

echo "$KEYSTORE_B64" | base64 -d > tubetube-release.jks
cat > keystore.properties <<EOF
storeFile=../tubetube-release.jks
storePassword=${STORE_PASS}
keyAlias=${KEY_ALIAS}
keyPassword=${KEY_PASS}
EOF
