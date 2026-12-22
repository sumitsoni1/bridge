# Dev run. Visible console (so you see stack traces), same venv as serve.bat.
#
#   .\run.ps1
#
# For the silent end-user flow, double-click serve.bat instead.

$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

if (-not (Test-Path ".venv\Scripts\python.exe")) {
    Write-Host "Creating venv..."
    python -m venv .venv
    .\.venv\Scripts\python.exe -m pip install --upgrade pip
    .\.venv\Scripts\python.exe -m pip install -r requirements.txt
}

# Note: python (not pythonw) so stderr shows up in this window.
& .\.venv\Scripts\python.exe bridge.py
