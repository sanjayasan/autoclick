#!/usr/bin/env bash
set -euo pipefail

APP_ID="${1:-com.auto.autoclick}"
APP_NAME="${2:-AutoClick}"
REPO_NAME="${3:-autoclick}"
GH_USER="$(gh api user -q .login)"

LINK="$(python3 - "$APP_ID" "$APP_NAME" "$GH_USER" "$REPO_NAME" <<'PY'
import json, sys, urllib.parse
app_id, app_name, gh_user, repo_name = sys.argv[1:5]
payload = json.dumps({
    "id": app_id,
    "url": f"https://github.com/{gh_user}/{repo_name}",
    "author": gh_user,
    "name": app_name,
}, separators=(",", ":"))
print("https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/" + urllib.parse.quote(payload, safe=""))
PY
)"

echo "Obtainium direct redirect link:"
echo "$LINK"
echo ""
echo "Markdown snippet for README.md:"
echo "[![Add to Obtainium](https://img.shields.io/badge/Add%20to-Obtainium-purple?style=for-the-badge)]($LINK)"
