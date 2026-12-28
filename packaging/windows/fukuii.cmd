@echo off
rem fukuii launcher installed by the Windows installer (packaging\windows). The installer ships a Java 25 runtime
rem in runtime\ next to this file and puts this folder on the PATH. bin\fukuii.bat would take JAVA_HOME first, then
rem the java on PATH, and an older Java refuses fukuiis options, so pass the bundled runtime with the launchers own
rem -java-home. FUKUII_JAVA_HOME, if set, names another Java (25 or newer) to run on instead.
setlocal
set "_FUKUII_JH=%FUKUII_JAVA_HOME%"
if not defined _FUKUII_JH set "_FUKUII_JH=%~dp0runtime"
rem B-125: Java 24+ prints a sun.misc.Unsafe warning (Scala 3 lazy vals) over the first TUI frame; this flag
rem silences it. fukuii.bat appends FUKUII_OPTS to the java command line.
set "FUKUII_OPTS=--sun-misc-unsafe-memory-access=allow %FUKUII_OPTS%"
call "%~dp0bin\fukuii.bat" -java-home "%_FUKUII_JH%" %*
exit /b %ERRORLEVEL%
