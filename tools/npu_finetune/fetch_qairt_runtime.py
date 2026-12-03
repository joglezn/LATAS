#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Like fetch_qairt_tools.py, but for what the Android BUILD needs from Qualcomm's QAIRT SDK (free Community zip): the QNN headers, the phone's
runtime libraries (lib/aarch64-android: libQnnHtp.so, libQnnSystem.so, libQnnHtpV73/V75/V79/V81Stub.so; lib/hexagon-v73/75/79/81/unsigned:
libQnnHtpV*.so and libQnnHtpV*Skel.so) and the licence/notice files that travel with them in the APK. A few tens of MB by HTTP range requests.

    python3 fetch_qairt_runtime.py <output dir>      # then: export QNN_SDK_ROOT=<output dir>
"""
import os, re, sys
sys.argv = sys.argv[:2]
import fetch_qairt_tools as f   # noqa: E402  (same directory)

f.PATTERN = (r"(/include/QNN/"
             r"|/lib/aarch64-android/(libQnnHtp\.so|libQnnSystem\.so|libQnnHtpV(73|75|79|81)Stub\.so)$"
             r"|/lib/hexagon-v(73|75|79|81)/unsigned/libQnnHtpV(73|75|79|81)(Skel)?\.so$"
             r"|/(LICENSE\.pdf|NOTICE\.txt|QNN_NOTICE\.txt)$)")
f.main()
