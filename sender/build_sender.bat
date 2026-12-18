@echo off
rem Builds VseeCastSender.exe locally (needs Python 3.10+). Copyright (c) 2026 RPautomation
cd /d "%~dp0"
python -m pip install --upgrade pyinstaller || goto :error
python -m PyInstaller --onefile --noconsole --name VseeCastSender vseecast_sender.py || goto :error
echo.
echo Built: %~dp0dist\VseeCastSender.exe
pause
exit /b 0
:error
echo Build failed.
pause
exit /b 1
