#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

# Compiles an already quantized DLC for one chip (the last step of convert_quantize_compile.sh, on its own): the
# quantized model does not depend on the chip, only this step is repeated per Hexagon generation.
#   source env.sh ~/qairt ~/qenv
#   bash compile_chip.sh <quantized.dlc> <graph name> <soc id> <arch> <out dir>
# e.g. compile_chip.sh work/q/part1_q.dlc part1 57 v75 work/sm8650      -> work/sm8650/part1.bin
# soc / arch: 43 v73 (8 Gen 2, sm8550), 57 v75 (8 Gen 3, sm8650), 69 v79 (8 Elite, sm8750), 87 v81 (8 Elite Gen 5, sm8850).
# The graph name is the DLC's graph (the converter names it after its output file: part1, text_encoder, vae, ...).
set -euo pipefail
DLC="$(readlink -f "$1")"; NAME="$2"; SOC="$3"; ARCH="$4"; OUT="$5"
mkdir -p "$OUT"; OUT="$(readlink -f "$OUT")"
cat > "$OUT/$NAME.htp.json" <<JSON
{"graphs":[{"graph_names":["$NAME"],"O":3}],
 "devices":[{"soc_id":$SOC,"dsp_arch":"$ARCH","cores":[{"core_id":0,"perf_profile":"burst"}]}]}
JSON
cat > "$OUT/$NAME.be.json" <<JSON
{"backend_extensions":{"shared_library_path":"$QAIRT_DIR/lib/x86_64-linux-clang/libQnnHtpNetRunExtensions.so","config_file_path":"$OUT/$NAME.htp.json"}}
JSON
"$QGEN" --backend "$QAIRT_DIR/lib/x86_64-linux-clang/libQnnHtp.so" --model "$QAIRT_DIR/lib/x86_64-linux-clang/libQnnModelDlc.so" \
    --dlc_path "$DLC" --binary_file "$NAME" --output_dir "$OUT" --config_file "$OUT/$NAME.be.json" > "$OUT/$NAME.log" 2>&1 || true
rm -f "$OUT/$NAME.htp.json" "$OUT/$NAME.be.json"
if [ ! -s "$OUT/$NAME.bin" ]; then echo "FAILED: no $OUT/$NAME.bin (see $OUT/$NAME.log)"; exit 1; fi
ls -la "$OUT/$NAME.bin"
