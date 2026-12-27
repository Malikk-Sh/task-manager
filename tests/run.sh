#!/usr/bin/env bash
# Проверки сбора метрик без телефона
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p build/test
javac -nowarn -encoding utf-8 -d build/test src/dev/malikk/taskmanager/Collector.java tests/CollectorTest.java
java -cp build/test dev.malikk.taskmanager.CollectorTest "$@"
