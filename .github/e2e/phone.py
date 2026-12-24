"""Drives the app on an emulator as a user would: by what is on the screen."""
import base64
import io
import re
import subprocess
import time
import xml.etree.ElementTree as ET


def adb(*args, check=True, timeout=60):
    r = subprocess.run(["adb", *args], capture_output=True, timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError(f"adb {args}: {r.stdout.decode()} {r.stderr.decode()}")
    return r.stdout


def shell(command, check=False, timeout=60):
    return adb("shell", command, check=check, timeout=timeout).decode(errors="replace")


class Node:
    def __init__(self, e):
        self.text, self.desc, self.cls = e.get("text"), e.get("content-desc"), e.get("class")
        self.checked = e.get("checked") == "true"
        self.enabled = e.get("enabled") == "true"
        self.clickable = e.get("clickable") == "true"
        x0, y0, x1, y1 = map(int, re.findall(r"\d+", e.get("bounds")))
        self.box = (x0, y0, x1, y1)
        self.at = ((x0 + x1) // 2, (y0 + y1) // 2)


def screen():
    for _ in range(5):
        # It writes nothing while the screen keeps changing.
        shell("rm -f /data/local/tmp/w.xml; uiautomator dump /data/local/tmp/w.xml")
        text = adb("exec-out", "cat", "/data/local/tmp/w.xml", check=False).decode(errors="replace")
        try:
            return [Node(e) for e in ET.fromstring(text).iter("node")]
        except ET.ParseError:
            time.sleep(1)
    return []


def matches(node, what):
    for value in (node.text, node.desc):
        if value and (value == what or isinstance(what, re.Pattern) and what.search(value)):
            return True
    return False


def find(what, wait=15):
    end = time.time() + wait
    while True:
        for n in screen():
            if matches(n, what) and n.box[2] > n.box[0] and n.box[3] > n.box[1]:
                return n
        if time.time() > end:
            return None
        time.sleep(0.5)


def need(what, wait=20):
    n = find(what, wait)
    if n is None:
        raise AssertionError(f"not on the screen: {what!r}; there is: {texts()}")
    return n


def texts():
    return [t for n in screen() for t in (n.text, n.desc) if t]


def tap(what, wait=20):
    n = need(what, wait)
    shell("input tap %d %d" % n.at)
    time.sleep(0.8)
    return n


def press(what):
    """Taps the last one: a button and not the title, a row and not the search field."""
    need(what)
    n = [n for n in screen() if matches(n, what)][-1]
    shell("input tap %d %d" % n.at)
    time.sleep(0.8)


def hold(what):
    n = need(what)
    shell("input swipe %d %d %d %d 900" % (*n.at, *n.at))
    time.sleep(0.8)


def back(times=1):
    for _ in range(times):
        shell("input keyevent 4")
        time.sleep(0.8)


def write(text):
    shell(f"input text '{text}'")
    time.sleep(0.8)


def shot(name):
    """Prints the screen, small, into the job's log (the data in it is made up)."""
    from PIL import Image

    image = Image.open(io.BytesIO(adb("exec-out", "screencap", "-p"))).convert("RGB")
    image.thumbnail((420, 900))
    out = io.BytesIO()
    image.save(out, "JPEG", quality=60)
    data = base64.b64encode(out.getvalue()).decode()
    for i in range(0, len(data), 4000):
        print(f"@SHOT {name} {i // 4000} {data[i:i + 4000]}")
