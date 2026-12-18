#!/usr/bin/env bash
set -euo pipefail
src=$(realpath "$(dirname "$0")/../..")
docker run --rm --network none --user "$(id -u):$(id -g)" -e TZ=UTC \
  -v "$src/../alpharsix/common/src/main/java:/src/common:ro" \
  -v "$src/../alpharsix/engine/src/main/java:/src/engine:ro" \
  -v "$src/../alpharsix/indicator/src/main/java:/src/indicator:ro" \
  -v "$src/../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/research/AlphaSampler.java:/src/AlphaSampler.java:ro" \
  -v "$src/../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/research/BaseFeatureSampler.java:/src/BaseFeatureSampler.java:ro" \
  -v "$src/../alpharsix/backtest/src/main/java/com/quant/alpharsix/backtest/research/MicroEventSampler.java:/src/MicroEventSampler.java:ro" \
  -v "$src/tests/integration/sdk/CoreConsumer.java:/src/CoreConsumer.java:ro" \
  --entrypoint bash maven:3.9-eclipse-temurin-25 -ec '
    for m in common engine indicator; do
      mkdir "/tmp/$m"
      javac -J-Duser.timezone=UTC -proc:none --release 25 -cp /tmp/common.jar -d "/tmp/$m" $(find "/src/$m" -name "*.java")
      jar cf "/tmp/$m.jar" -C "/tmp/$m" .
    done
    # Deliberately omit CLI, IO, labels, backtest, AI and Spring from the factor compiler.
    javac -J-Duser.timezone=UTC -proc:none --release 25 -cp "/tmp/common.jar:/tmp/engine.jar:/tmp/indicator.jar" -d /tmp/factor /src/AlphaSampler.java /src/BaseFeatureSampler.java /src/MicroEventSampler.java
    echo "PASS: isolated factor compilation"
    java -Duser.timezone=UTC -cp "/tmp/common.jar:/tmp/engine.jar:/tmp/indicator.jar" /src/CoreConsumer.java'
