#!/bin/bash
# Decode the PlayHub app icon (stored as base64 text because snapshot
# pushes cannot carry binary files) into the single-size AppIcon set.
# Runs before xcodebuild (Codemagic step) and as an Xcode pre-build
# script (Appcircle), so actool always sees the current 1024 icon.
set -e
cd "$(dirname "$0")/.."
ICON_SET="iosApp/Assets.xcassets/AppIcon.appiconset"
base64 -D -i scripts/app-icon-1024.png.b64 -o "$ICON_SET/AppIcon-1024.png" 2>/dev/null \
  || base64 -d scripts/app-icon-1024.png.b64 > "$ICON_SET/AppIcon-1024.png"
# Single-size icon set: drop legacy per-size PNGs so actool has no
# unassigned children. Contents.json references only AppIcon-1024.png.
for f in "$ICON_SET"/AppIcon-*.png; do
  [ "$f" = "$ICON_SET/AppIcon-1024.png" ] || rm -f "$f"
done
echo "App icon decoded to $ICON_SET/AppIcon-1024.png"
