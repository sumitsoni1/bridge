@echo off
rem Bridge for Windows -- one-click launcher.
rem
rem Double-click this file. The first run creates a venv and installs the
rem Python dependencies; subsequent runs are instant (3-4 sec to tray icon).
rem
rem Needs Python 3.9+ on PATH. If you don't have it:
rem   1. Install from https://www.python.org/downloads/
rem   2. Tick "Add Python to PATH" during install.
rem
rem To run without the venv (dev):  python bridge.py

setlocal
cd /d "%~dp0"

rem --- Locate Python --------------------------------------------------------
set PY=python
where %PY% >nul 2>&1
if errorlevel 1 (
    rem Python launcher is the cleanest fallback -- comes with every official
    rem installer and bridges the "python vs py" confusion.
    set PY=py -3
    where py >nul 2>&1
    if errorlevel 1 (
        echo.
        echo   Python is not on PATH.
        echo   Install Python 3.9 or newer from https://www.python.org/downloads/
        echo   and tick "Add Python to PATH" during install. Then re-run this file.
        echo.
        pause
        exit /b 1
    )
)

rem --- First-run venv + dependency install ----------------------------------
rem We use a project-local venv so the install never requires admin rights
rem and never pollutes the user's global site-packages.
if not exist ".venv\Scripts\python.exe" (
    echo Setting up Bridge for the first time. This takes about a minute.
    %PY% -m venv .venv
    if errorlevel 1 (
        echo Could not create the venv. Is the Python installation complete?
        pause
        exit /b 1
    )
    .venv\Scripts\python.exe -m pip install --upgrade pip --quiet
    .venv\Scripts\python.exe -m pip install -r requirements.txt --quiet
    if errorlevel 1 (
        echo Dependency install failed. Check your internet connection.
        pause
        exit /b 1
    )
)

rem --- Run ------------------------------------------------------------------
rem pythonw runs without a console window -- the tray icon is the only UI.
.venv\Scripts\pythonw.exe bridge.py
