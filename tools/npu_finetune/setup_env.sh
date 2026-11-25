#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

# One-time setup on Ubuntu 24.04 (Python 3.12), tested on that. QAIRT 2.51 supports Python 3.10 and 3.12 only.
#   bash setup_env.sh ~/qairt ~/qenv
set -euo pipefail
QAIRT_DIR="${1:-$HOME/qairt}"; QENV="${2:-$HOME/qenv}"
here="$(cd "$(dirname "$0")" && pwd)"
sudo apt-get install -y libc++1 libc++abi1 libunwind8 python3.12-venv      # the SDK's x86 tools link libc++
python3.12 -m venv "$QENV"
# Versions: the SDK's own list (bin/check-python-dependency) with onnx 1.18: onnx 1.23 lacks `onnx.version`
# and the converter crashes.
"$QENV/bin/pip" install --no-cache-dir "numpy==1.26.4" "onnx==1.18.0" onnxruntime protobuf pyyaml packaging \
    "pydantic==2.8.2" attrs jsonschema decorator aenum absl-py mako psutil six tabulate scipy pandas rich \
    typing-extensions safetensors joblib lxml pillow "optuna==3.3.0" scikit-optimize invoke mock pathlib2 \
    matplotlib plotly dash paramiko xlsxwriter pytest
python3 "$here/fetch_qairt_tools.py" "$QAIRT_DIR"
echo "ok. Next: source $here/env.sh $QAIRT_DIR $QENV"
