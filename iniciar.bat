@echo off
cd /d "%~dp0"
set PY=python
python --version >nul 2>&1
if errorlevel 1 set PY=py
%PY% --version >nul 2>&1
if errorlevel 1 (
  echo Python nao encontrado. Instale em https://www.python.org/downloads/
  pause
  exit /b 1
)
%PY% -m pip install -q aiohttp
%PY% server.py
pause
