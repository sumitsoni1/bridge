#!/bin/zsh
# Builds build/Bridge.app (ad-hoc signed; first launch: right-click → Open).
set -euo pipefail
cd "$(dirname "$0")"

APP=build/Bridge.app
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
# Plain swiftc: works with just the Command Line Tools (no Xcode needed).
# Universal: arm64 alone will not launch on an Intel Mac.
TMP=build/arch; mkdir -p "$TMP"
swiftc -O -target arm64-apple-macos12.0  -o "$TMP/Bridge-arm64"  Sources/Connector/*.swift
swiftc -O -target x86_64-apple-macos12.0 -o "$TMP/Bridge-x86_64" Sources/Connector/*.swift
lipo -create "$TMP/Bridge-arm64" "$TMP/Bridge-x86_64" -output "$APP/Contents/MacOS/Bridge"
rm -rf "$TMP"

cp Bridge.icns "$APP/Contents/Resources/Bridge.icns"

cat > "$APP/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleIdentifier</key><string>com.sumit.connector</string>
    <key>CFBundleName</key><string>Bridge</string>
    <key>CFBundleDisplayName</key><string>Bridge</string>
    <key>CFBundleExecutable</key><string>Bridge</string>
    <key>CFBundlePackageType</key><string>APPL</string>
    <key>CFBundleIconFile</key><string>Bridge</string>
    <key>CFBundleShortVersionString</key><string>1.0</string>
    <key>CFBundleVersion</key><string>1</string>
    <key>LSMinimumSystemVersion</key><string>12.0</string>
    <key>LSUIElement</key><true/>
    <key>NSLocalNetworkUsageDescription</key>
    <string>Bridge exchanges screenshots and files with your paired phone on the local network.</string>
    <!-- "Open With → Bridge" in Finder sends the file to the phone. Alternate: never the default app. -->
    <key>CFBundleDocumentTypes</key>
    <array><dict>
        <key>CFBundleTypeName</key><string>Any file</string>
        <key>CFBundleTypeRole</key><string>Viewer</string>
        <key>LSHandlerRank</key><string>Alternate</string>
        <key>LSItemContentTypes</key><array><string>public.data</string></array>
    </dict></array>
    <key>NSBonjourServices</key>
    <array><string>_connector._tcp</string></array>
</dict>
</plist>
PLIST

codesign --force --deep --sign - "$APP"
echo "Built $(pwd)/$APP"

# Zip for another Mac. ditto, not zip: keeps the signature intact and adds no ._ files.
ditto -c -k --norsrc --keepParent "$APP" ../Bridge-mac.zip
echo "Zipped $(cd .. && pwd)/Bridge-mac.zip"
