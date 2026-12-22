#!/usr/bin/env python3
"""Validate bundled resource parity, formatting arguments, and the declared locale list."""
from collections import Counter
from pathlib import Path
import re
import xml.etree.ElementTree as ET

res = Path(__file__).resolve().parent.parent / "app/src/main/res"


def read_values(directory):
    results = {}
    for f in sorted(directory.glob("*.xml")):
        for e in ET.parse(f).getroot():
            if e.tag not in {"string", "string-array", "plurals"}:
                continue
            key = e.tag, e.attrib["name"]
            assert key not in results, f"Duplicate {key}: {f}"
            if e.tag == "string":
                results[key] = ("".join(e.itertext()),)
            else:
                results[key] = tuple("".join(item.itertext()) for item in e)
    return results


def arguments(text):
    pattern = r"%(?:([1-9]\d*)\$)?[-+# 0,(<]*\d*(?:\.\d+)?([diouxXeEfgGaAcCsSbBhH])"
    return Counter(re.findall(pattern, text.replace("%%", "")))


zh, en = read_values(res / "values"), read_values(res / "values-en")
assert set(zh) == set(en), f"EN missing {set(zh)-set(en)}, CN missing {set(en)-set(zh)}"
for key, cn in zh.items():
    english = en[key]
    assert len(cn) == len(english), f"Inconsistent item list: {key}"
    for left, right in zip(cn, english):
        assert left.strip() and right.strip(), f"Blank localized text: {key}"
        assert arguments(left) == arguments(right), f"Placeholder mismatch: {key}"
assert zh["string", "steady_name"] == ("FrameLoop 屏幕录制",)
assert en["string", "steady_name"] == ("FrameLoop Screen Recorder",)
assert zh["string", "language_cn"] == en["string", "language_cn"] == ("简体中文",)
assert zh["string", "language_en"] == en["string", "language_en"] == ("English",)
locales = ET.parse(res / "xml/app_locales.xml").getroot()
key = "{http://schemas.android.com/apk/res/android}name"
assert {entry.attrib[key] for entry in locales} == {"zh-CN", "en"}
print(f"PASS: Chinese and English contain the same {len(zh)} localized resources and argument types")
