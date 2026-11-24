# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
# source this file:  source tools/npu_finetune/env.sh <qairt dir> <venv dir>
# QAIRT_DIR: where fetch_qairt_tools.py put the SDK parts. QENV: the Python 3.12 venv made by setup_env.sh.
export QAIRT_DIR="${1:-$HOME/qairt}"
export QENV="${2:-$HOME/qenv}"
export QAIRT_SDK_ROOT="$QAIRT_DIR"
export PYTHONPATH="$QAIRT_DIR/lib/python"
export LD_LIBRARY_PATH="$QAIRT_DIR/lib/x86_64-linux-clang"
export QCONV="$QENV/bin/python $QAIRT_DIR/bin/x86_64-linux-clang/qairt-converter"
export QQUANT="$QENV/bin/python $QAIRT_DIR/bin/x86_64-linux-clang/qairt-quantizer"
export QGEN="$QAIRT_DIR/bin/x86_64-linux-clang/qnn-context-binary-generator"
