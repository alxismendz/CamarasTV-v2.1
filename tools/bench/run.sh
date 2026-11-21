#!/usr/bin/env bash
# Banco de pruebas del motor de grabación/descubrimiento/audio.
# Requisitos: kotlinc (2.0+), java 17+, ffmpeg y ffprobe en el PATH (ffmpeg con libx264 y libx265).
# Todo ocurre en 127.0.0.x: no toca tu red ni tus cámaras.
set -euo pipefail
cd "$(dirname "$0")/../.."
OUT=build/bench
rm -rf "$OUT" && mkdir -p "$OUT/core" "$OUT/bench"
kotlinc core/src/main/kotlin -d "$OUT/core" -jvm-target 17
kotlinc -cp "$OUT/core" tools/bench -d "$OUT/bench" -jvm-target 17
STDLIB="$(dirname "$(readlink -f "$(command -v kotlinc)")")/../lib/kotlin-stdlib.jar"
java -Dbench.dir="$OUT/work" -cp "$OUT/core:$OUT/bench:$STDLIB" bench.BenchKt
