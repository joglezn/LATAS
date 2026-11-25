#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Downloads only the parts of Qualcomm's QAIRT SDK (the free Community zip, ~3 GB) that the
conversion needs, by reading single files out of the remote zip with HTTP range requests:
the converter / quantizer Python packages, the x86-64 libraries and the context-binary tools.
About 250 MB are downloaded and ~700 MB written. Tested (it produced a working converter,
quantizer and context-binary generator).

    python3 fetch_qairt_tools.py <output dir>        # e.g. ~/qairt
"""
import os, re, struct, subprocess, sys, zipfile

VERSION = "2.51.0.260929"
URL = ("https://softwarecenter.qualcomm.com/api/download/software/sdks/"
       f"Qualcomm_AI_Runtime_Community/All/{VERSION}/v{VERSION}.zip")
PATTERN = (r"(/lib/python/"
           r"|/bin/x86_64-linux-clang/(qairt-(converter|quantizer)|qnn-context-binary-generator|qnn-context-binary-utility|qnn-net-run)$"
           r"|/bin/envsetup.sh$|/bin/check-python-dependency$"
           r"|/lib/x86_64-linux-clang/lib(DlModelTools|Py|QnnHtpPrepare|QnnModelDlc|QnnHtp\.|QnnHtpNetRunExtensions|QnnSystem|QnnIr|QnnCpu|QnnHtpV73|aisw|c\+\+)[^/]*$)")


def curl_range(a, b):
    return subprocess.run(["curl", "-sSL", "-m", "900", "-r", f"{a}-{b}", URL], capture_output=True, check=True).stdout


def main():
    out = sys.argv[1]
    os.makedirs(out, exist_ok=True)
    head = subprocess.run(["curl", "-sSL", "-m", "60", "-r", "0-0", "-D", "-", "-o", "/dev/null", URL],
                          capture_output=True, text=True).stdout
    size = int(re.search(r"content-range:\s*bytes 0-0/(\d+)", head, re.I).group(1))
    tail_n = 1 << 22
    sparse = os.path.join(out, ".sparse.zip")        # sparse file: only the parts we fetch are written
    with open(sparse, "wb") as f:
        f.truncate(size)
        f.seek(size - tail_n)
        f.write(curl_range(size - tail_n, size - 1))
    infos = sorted((i for i in zipfile.ZipFile(sparse).infolist()
                    if re.search(PATTERN, i.filename) and not i.is_dir()), key=lambda i: i.header_offset)
    print(len(infos), "files,", round(sum(i.compress_size for i in infos) / 1e6), "MB to download")
    i = 0
    while i < len(infos):                              # batches of nearby files = fewer requests
        j, start = i, infos[i].header_offset
        end = start
        while j < len(infos) and infos[j].header_offset - end < 4_000_000 and \
                infos[j].header_offset + infos[j].compress_size + 4200 - start < 60_000_000:
            end = infos[j].header_offset + infos[j].compress_size + 4200
            j += 1
        with open(sparse, "r+b") as f:
            f.seek(start)
            f.write(curl_range(start, end - 1))
        zf = zipfile.ZipFile(sparse)
        for k in range(i, j):
            info = infos[k]
            dest = os.path.join(out, info.filename.split(f"qairt/{VERSION}/", 1)[1])
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            with zf.open(info) as src, open(dest, "wb") as dst:
                dst.write(src.read())
            os.chmod(dest, 0o755 if "/bin/" in info.filename else 0o644)
        i = j
    os.remove(sparse)
    print("done:", out)


if __name__ == "__main__":
    main()
