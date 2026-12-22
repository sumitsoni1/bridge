# Build a standalone Bridge.exe with PyInstaller.
#
#   .\build.ps1
#
# Produces build\Bridge.exe (~35 MB). Ships with its own Python runtime, so
# the end user doesn't need to install Python. Mirror of mac/build.sh.

$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

if (-not (Test-Path ".venv\Scripts\python.exe")) {
    python -m venv .venv
    .\.venv\Scripts\python.exe -m pip install --upgrade pip
    .\.venv\Scripts\python.exe -m pip install -r requirements.txt
}
.\.venv\Scripts\python.exe -m pip install --quiet "pyinstaller>=6,<7"

# Pick the icon (PNG is fine; PyInstaller converts to ICO internally).
$icon = "..\icon\bridge-icon-512.png"
if (-not (Test-Path $icon)) { $icon = "" }

$iconArg = @()
if ($icon -ne "") { $iconArg = @("--icon", $icon) }

# --noconsole: tray-only UI, no cmd window flashing.
# --onefile:   single Bridge.exe. Slightly slower start, way easier to ship.
# --add-data:  bundle the icon so the tray can find it when frozen.
& .\.venv\Scripts\python.exe -m PyInstaller `
    --noconsole --onefile --clean `
    --name Bridge `
    --add-data "..\icon\bridge-icon-512.png;icon" `
    @iconArg `
    bridge.py

Write-Host ""
Write-Host "Built dist\Bridge.exe"
