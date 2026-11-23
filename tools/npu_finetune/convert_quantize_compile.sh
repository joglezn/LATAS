#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

# unet.onnx -> unet.dlc (fp16 weights) -> quantized w8a16 DLC -> HTP context binary for Hexagon v73
# (Snapdragon 8 Gen 2). Needs `source env.sh` first. Every step prints the flags it uses; the tiny-model
# smoke test of convert + quantize + generate passed, the full-size run has NOT been done: expect to
# tune the quantizer flags (see README, "Quantization").
#   bash convert_quantize_compile.sh unet.onnx calib/input_list.txt out
set -euo pipefail
ONNX="$1"; LIST="$2"; OUT="${3:-out}"; mkdir -p "$OUT"
SOC_ID="${SOC_ID:-43}"; ARCH="${ARCH:-v73}"          # SM8550 = 43 / v73; 8 Gen 3 = 57 / v75; 8 Elite = 69 / v79
NAME="${NAME:-unet}"                                   # NAME=text_encoder for the text encoder

# A step whose output is newer than its input is skipped (rerun after a failure without redoing the rest).
echo "== 1/3 convert ONNX -> DLC (static shapes, fp16 weights)"
if [ "$OUT/$NAME.dlc" -nt "$ONNX" ]; then echo "(up to date, skipped)"; else
$QCONV --input_network "$ONNX" --output_path "$OUT/$NAME.dlc" --float_bitwidth 16 ${CONV_EXTRA:-}   # e.g. --quantization_overrides x.json
fi
ls -la "$OUT/$NAME.dlc"

echo "== 2/3 quantize: 8-bit weights, 16-bit activations, per-channel weights, ${ACT_CALIB:-min-max} activation calibration"
# Inputs and outputs of the result are 16-bit quantized (what npu_engine.cpp expects: it quantizes the
# latent / timestep / embeddings itself and dequantizes the output). Do NOT pass --preserve_io_datatype.
if [ "$OUT/${NAME}_q.dlc" -nt "$OUT/$NAME.dlc" ] && [ "$OUT/${NAME}_q.dlc" -nt "$LIST" ]; then echo "(up to date, skipped)"; else
$QQUANT --input_dlc "$OUT/$NAME.dlc" --input_list "$LIST" --output_dlc "$OUT/${NAME}_q.dlc" \
    --weights_bitwidth 8 --act_bitwidth 16 --bias_bitwidth 32 \
    --use_per_channel_quantization \
    --act_quantizer_calibration ${ACT_CALIB:-min-max} ${ACT_CALIB_EXTRA:-} \
    ${QUANT_EXTRA:-}
fi
ls -la "$OUT/${NAME}_q.dlc"

echo "== 3/3 compile for HTP $ARCH (soc $SOC_ID)"
cat > "$OUT/htp.json" <<JSON
{"graphs":[{"graph_names":["$NAME"],"O":3}],
 "devices":[{"soc_id":$SOC_ID,"dsp_arch":"$ARCH","cores":[{"core_id":0,"perf_profile":"burst"}]}]}
JSON
cat > "$OUT/be.json" <<JSON
{"backend_extensions":{"shared_library_path":"$QAIRT_DIR/lib/x86_64-linux-clang/libQnnHtpNetRunExtensions.so","config_file_path":"$PWD/$OUT/htp.json"}}
JSON
# The graph name inside the DLC is the ONNX graph name, not necessarily "unet": if the generator cannot find
# it, read the name with qnn-context-binary-utility or from the converter's log and set it in htp.json.
"$QGEN" --backend "$QAIRT_DIR/lib/x86_64-linux-clang/libQnnHtp.so" --model "$QAIRT_DIR/lib/x86_64-linux-clang/libQnnModelDlc.so" \
    --dlc_path "$OUT/${NAME}_q.dlc" --binary_file "$NAME" --output_dir "$PWD/$OUT" --config_file "$PWD/$OUT/be.json"
ls -la "$OUT/$NAME.bin"
echo "(an 'unexpected GraphHtpSettings option 66' error line is harmless: the binary is written anyway)"
