@echo off
setlocal
set "JAR="
for %%F in ("%~dp0claw-cli\target\claw-cli-*.jar") do if exist "%%~fF" set "JAR=%%~fF"
if not defined JAR for %%F in ("%~dp0claw-cli-*.jar") do if exist "%%~fF" set "JAR=%%~fF"
if not defined JAR (
    echo claw: jar not found. Run mvn clean package first. 1>&2
    exit /b 1
)
if not defined JAVA_OPTS set "JAVA_OPTS=-Xmx512m"
java %JAVA_OPTS% -jar "%JAR%" %*
exit /b %errorlevel%
