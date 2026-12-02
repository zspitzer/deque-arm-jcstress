@echo off
REM verify.bat   single-thread equivalence of every Arr against PlainArr, then concurrent smoke per synchronised Arr
REM JDK comes from the environment; don't pin a specific Temurin patch here

set "HERE=%~dp0"
if not exist "%HERE%test-output" mkdir "%HERE%test-output"
call mvn -q -f "%HERE%pom.xml" -DskipTests package > "%HERE%test-output\build.txt" 2>&1
if errorlevel 1 ( type "%HERE%test-output\build.txt" & exit /b 1 )
"%JAVA_HOME%\bin\java" -cp "%HERE%target\benchmarks.jar" bench.Verify > "%HERE%test-output\verify.txt" 2>&1
set RC=%errorlevel%
type "%HERE%test-output\verify.txt"
echo done. RC=%RC%  test-output\verify.txt
