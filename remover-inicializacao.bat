@echo off
reg delete "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v PCnator /f
echo.
echo O PCnator nao vai mais iniciar sozinho com o Windows.
pause
