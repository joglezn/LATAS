#!/usr/bin/env python3
"""Checks that every string of res/values/strings.xml (English) exists in res/values-es/strings.xml (Spanish) and the other way
round, and that both use the same printf placeholders (%d, %s, ...). Only the standard library is needed."""
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

RES = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "res"
PLACEHOLDER = re.compile(r"%(?:\d+\$)?[-#+0,(]*\d*(?:\.\d+)?[a-zA-Z]")


def load(path):
    out = {}
    for el in ET.parse(path).getroot().iter("string"):
        out[el.get("name")] = "".join(el.itertext())
    return out


def main():
    en = load(RES / "values" / "strings.xml")
    es = load(RES / "values-es" / "strings.xml")
    problems = []
    for name in sorted(en.keys() - es.keys()):
        problems.append(f"missing in values-es: {name}")
    for name in sorted(es.keys() - en.keys()):
        problems.append(f"missing in values (English): {name}")
    for name in sorted(en.keys() & es.keys()):
        a, b = sorted(PLACEHOLDER.findall(en[name])), sorted(PLACEHOLDER.findall(es[name]))
        if a != b:
            problems.append(f"different placeholders in {name}: {a} vs {b}")
    if problems:
        print("\n".join(problems))
        return 1
    print(f"OK: {len(en)} strings, same names and placeholders in English and Spanish")
    return 0


if __name__ == "__main__":
    sys.exit(main())
