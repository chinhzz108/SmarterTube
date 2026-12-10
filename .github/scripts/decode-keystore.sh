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

umask 077
printf '%s' "$KEYSTORE_B64" | base64 -d > tubetube-release.jks
python3 - <<'PYEOF'
import os
from pathlib import Path

def escape_prop(val: str) -> str:
    val = val.replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n")
    if val.startswith(" "):
        val = "\\" + val
    return val

lines = [
    "storeFile=../tubetube-release.jks",
    f"storePassword={escape_prop(os.environ['STORE_PASS'])}",
    f"keyAlias={escape_prop(os.environ['KEY_ALIAS'])}",
    f"keyPassword={escape_prop(os.environ['KEY_PASS'])}",
]
Path("keystore.properties").write_text("\n".join(lines) + "\n", encoding="utf-8")
PYEOF
