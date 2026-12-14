#!/usr/bin/env python3
"""Tiny adb UI driver for emulator tests: dump the view tree, tap by text."""
import re, subprocess, sys, time, xml.etree.ElementTree as ET

ADB = "adb"

def sh(*a):
    return subprocess.run([ADB, "shell", *a], capture_output=True, text=True).stdout

def dump():
    sh("uiautomator", "dump", "/sdcard/ui.xml")
    return ET.fromstring(subprocess.run([ADB, "exec-out", "cat", "/sdcard/ui.xml"], capture_output=True, text=True).stdout)

def find(text, exact=False):
    for n in dump().iter("node"):
        t = n.get("text", "") + "|" + n.get("content-desc", "")
        if (text == n.get("text")) if exact else (text.lower() in t.lower()):
            return n
    return None

def center(n):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
    return (x1 + x2) // 2, (y1 + y2) // 2

def tap(text, exact=False, timeout=10):
    end = time.time() + timeout
    while time.time() < end:
        n = find(text, exact)
        if n is not None:
            x, y = center(n)
            sh("input", "tap", str(x), str(y))
            time.sleep(0.8)
            return True
        sh("input", "swipe", "500", "1500", "500", "900", "200")  # scroll a bit
        time.sleep(0.5)
    print(f"not found: {text}", file=sys.stderr)
    return False

def texts():
    return [n.get("text") for n in dump().iter("node") if n.get("text")]

if __name__ == "__main__":
    cmd = sys.argv[1]
    if cmd == "tap":
        sys.exit(0 if tap(sys.argv[2], exact=len(sys.argv) > 3) else 1)
    elif cmd == "texts":
        print("\n".join(texts()))
