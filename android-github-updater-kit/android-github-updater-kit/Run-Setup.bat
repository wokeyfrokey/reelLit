@echo off
cd /d "%~dp0"
python setup_updater.py || py setup_updater.py
pause
