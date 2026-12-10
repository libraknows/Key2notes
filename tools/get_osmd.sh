#!/usr/bin/env bash
# Downloads OpenSheetMusicDisplay (BSD-3-Clause) into the app's sheet viewer assets.
set -euo pipefail
tmp=$(mktemp -d)
(cd "$tmp" && npm pack opensheetmusicdisplay@1 --silent >/dev/null && tar xzf opensheetmusicdisplay-*.tgz)
cp "$tmp"/package/build/opensheetmusicdisplay.min.js app/src/main/assets/sheet/
ls -la app/src/main/assets/sheet/
grep -o '"version": "[^"]*"' "$tmp"/package/package.json
