"""Installs the APK on a running emulator and checks routing, logs and the delay
test end to end. The app being routed is Android's own shell (com.android.shell):
its connections are made with `nc`. Usage: run.py <apk> <package> [part]:
the parts start afresh, so they can run side by side."""
import re
import shlex
import subprocess
import sys
import time
import traceback
from contextlib import contextmanager

import phone
from exits import Exit, Subscription
from phone import adb, back, find, hold, need, press, shell, shot, tap, texts, write

APK, PKG = sys.argv[1:3]
PART = sys.argv[3] if len(sys.argv) > 3 else ""
DATA = f"/data/data/{PKG}"

PROFILE = """
mode: rule
log-level: warning
dns:
  enable: true
  enhanced-mode: fake-ip
  nameserver: [10.0.2.3]
tsubasa:
  name: Taxi-JP-Tsubasa
  server: "10.0.2.2:15300"
  password: "e2e-tunnel-password"
proxies:
  - {name: VMISS, type: socks5, server: 10.0.2.2, port: 1081, udp: true, username: e2e-user-name, password: e2e-node-password}
  - {name: Taxi-JP-Reality, type: socks5, server: 10.0.2.2, port: 1082, udp: true}
proxy-groups:
  - {name: PROXY, type: select, proxies: [Taxi-JP-Reality, Taxi-JP-Tsubasa, VMISS]}
  - {name: GOOGLE, type: select, proxies: [VMISS, Taxi-JP-Tsubasa, Taxi-JP-Reality]}
rules:
  - IP-CIDR,203.0.113.7/32,DIRECT,no-resolve
  - DOMAIN-SUFFIX,google.com,GOOGLE
  - GEOIP,LAN,DIRECT,no-resolve
  - MATCH,PROXY
"""

OK = "确认"
results = []


def check(name, ok, detail=""):
    results.append((name, ok))
    print(f"{'PASS' if ok else 'FAIL'}: {name}{'' if ok else f' -- {detail}'}", flush=True)


@contextmanager
def section(name, needed=False):
    """Goes on with the next section when this one breaks off, unless the rest needs it."""
    print(f"--- {name}", flush=True)
    try:
        yield
    except Exception as e:
        check(f"{name}: to its end", False, e)
        traceback.print_exc()
        try:
            shot(f"broken-{len(results)}")
            log = adb("logcat", "-d", "-t", "4000").decode(errors="replace").splitlines()
            print("\n".join([l for l in log if re.search(r"Clash|AndroidRuntime: (FATAL|\\s|Caused|Process)", l)][-40:]))
        except Exception:
            pass
        if needed:
            finish()


def finish():
    failed = [n for n, ok in results if not ok]
    print(f"{len(results) - len(failed)} of {len(results)} checks passed", *failed, sep="\n  ")
    sys.exit(1 if failed else 0)


def as_app(command):
    """Runs it as the shell app: adb itself is root here, which is no app."""
    return shell("su shell sh -c " + shlex.quote(command), timeout=30)


def linger(host, port):
    """Leaves a connection of the shell app open for a while."""
    subprocess.Popen(["adb", "shell", "su shell sh -c " + shlex.quote(f"sleep 50 | nc {host} {port}")],
                     stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    time.sleep(2)


def tcp(host="www.example.com", port=80):
    """Which exit a connection of the shell takes."""
    out = as_app(f"(printf 'GET / HTTP/1.0\\r\\nHost: {host}\\r\\n\\r\\n'; sleep 3) | timeout 12 nc -w 6 {host} {port}")
    if m := re.search(r"EXIT=(\S+)", out):
        return m[1]
    return "DIRECT" if "Example Domain" in out or "HTTP/1." in out else "none"


def udp(host="www.example.com", port=5000):
    out = as_app(f"echo hello | timeout 6 nc -u -w 3 {host} {port}")
    return m[1] if (m := re.search(r"EXIT=(\S+)", out)) else "none"


def expect(name, exit, kinds=("tcp", "udp"), host="www.example.com"):
    for kind, probe in (("tcp", tcp), ("udp", udp)):
        if kind not in kinds:
            continue
        got = None
        for _ in range(4):  # the core takes a moment to load the change
            got = probe(host)
            if got == exit:
                break
            time.sleep(1.5)
        check(f"{name} ({kind} -> {exit})", got == exit, f"went to {got}")


def open_main():
    shell(f"am start -W -n {PKG}/com.github.kr328.clash.MainActivity")
    time.sleep(1.5)


def set_app(exit_text, confirm=False, leave="home"):
    """Sends the shell app to an exit through the app routing page, and leaves it
    as people do: straight to another app, or by going back."""
    open_main()
    tap("应用分流")
    tap("查找")
    write("com.android.shell")
    press("com.android.shell")
    tap(exit_text)
    if confirm:
        shot("confirm")
        tap(OK)
    time.sleep(1.5)
    shown = texts()
    if leave == "home":
        shell("input keyevent 3")
    else:
        for _ in range(5):
            if find("网站分流", 1):
                break
            back()
    return shown


def running():
    return "tun" in shell("ip -o link | grep -o 'tun[0-9]*'")


def wait_vpn(on, wait=40):
    end = time.time() + wait
    while time.time() < end:
        if running() == on:
            time.sleep(2)
            return True
        time.sleep(1)
    return False


def main():
    vmiss, jp = Exit("VMISS", 1081), Exit("Taxi-JP-Reality", 1082)
    subscription = Subscription(8000)
    subscription.text = PROFILE

    with section("install", needed=True):
        adb("root", check=False)
        time.sleep(3)
        adb("wait-for-device")
        adb("install", "-r", "-g", APK, timeout=240)
        shell(f"appops set {PKG} ACTIVATE_VPN allow")
        shell(f"cmd locale set-app-locales {PKG} --locales zh-CN")
        shell("settings put global window_animation_scale 0; settings put global transition_animation_scale 0; settings put global animator_duration_scale 0")
        open_main()
        shot("main")

    with section("add the subscription", needed=True):
        shell(f"am start -W -a android.intent.action.VIEW -d 'clash://install-config?name=e2e&url=http%3A%2F%2F10.0.2.2%3A8000%2Fsub%3Ftoken%3De2e-sub-token' {PKG}")
        tap("保存")
        time.sleep(4)
        open_main()
        tap("配置")
        tap("e2e")
        time.sleep(1)
        back()

    with section("start", needed=True):
        tap("点此启动")
        check("the VPN starts", wait_vpn(True), texts())
        expect("nothing set: the subscription decides", "Taxi-JP-Reality")

    if PART in ("", "routing"):
        with section("app routing"):
            open_main()
            tap("应用分流")
            shot("apps")
            back()
            open_main()
            tap("应用分流")
            tap("查找")
            write("com.android.shell")
            press("com.android.shell")
            options = texts()
            shot("exits")
            for name in ("按订阅规则", "直连", "绕过 VPN", "拒绝", "PROXY", "GOOGLE"):
                check(f"the list of exits has {name}", name in options, options)
            shell("input swipe 500 1500 500 500 300")
            options = texts()
            for name in ("VMISS", "Taxi-JP-Reality", "Taxi-JP-Tsubasa"):
                check(f"the list of exits has {name}", name in options, options)
            tap("VMISS")
            time.sleep(1.5)
            check("the row shows the exit", "VMISS" in texts(), texts())
            shot("app-set")
            back(2)
            expect("app to a node", "VMISS")

            shown = set_app("直连")
            check("the row shows direct", "直连" in shown, shown)
            expect("app direct", "DIRECT", ("tcp",))
            seen = len(vmiss.seen) + len(jp.seen)
            udp()
            check("app direct: UDP reaches no node", len(vmiss.seen) + len(jp.seen) == seen, "a node saw it")

            set_app("拒绝")
            expect("app rejected", "none")

    if PART in ("", "routing"):
        with section("site routing"):
            set_app("直连")
            open_main()
            tap("网站分流")
            tap("添加网站")
            write("https://example.com/some/page")
            shot("site-add")
            tap("选择出口")
            tap("VMISS")
            check("the exit is taken over", need(re.compile("^出口")).text == "出口：VMISS")
            tap(OK)
            time.sleep(1.5)
            shown = texts()
            check("the site is in the list", "example.com" in shown, shown)
            check("the groups show what is selected", any("当前 VMISS" in t for t in shown), shown)
            shot("sites")
            back()
            expect("a site wins over the app's own exit", "VMISS")
            expect("another site follows the app", "DIRECT", ("tcp",), "www.example.org")

    if PART in ("", "routing"):
        with section("outside the VPN"):
            set_app("绕过 VPN", confirm=True)
            time.sleep(3)
            wait_vpn(True)
            time.sleep(4)
            expect("outside the VPN not even a site rule counts", "DIRECT", ("tcp",))
            prefs = shell(f"grep -rl com.android.shell {DATA}/shared_prefs")
            check("access control has the app ticked", bool(prefs.strip()), prefs)
            set_app("VMISS", leave="back")
            wait_vpn(True)
            time.sleep(4)
            expect("back in the VPN", "VMISS", host="www.example.org")
            prefs = shell(f"grep -rl com.android.shell {DATA}/shared_prefs")
            check("access control has the tick taken off", not prefs.strip(), prefs)

    if PART in ("", "keeping"):
        with section("update, restart, a node that goes"):
            set_app("VMISS")
            before = shell(f"cat {DATA}/files/routing/*.json")
            hits = subscription.hits
            update_profile()
            check("the subscription is fetched again", subscription.hits > hits)
            check("an update leaves the settings alone", shell(f"cat {DATA}/files/routing/*.json") == before)
            check("the subscription's file has none of it", "PROCESS-NAME" not in shell(f"cat {DATA}/files/imported/*/config.yaml"))
            expect("after the update", "VMISS", ("tcp",), "www.example.org")

            subscription.text = PROFILE.replace("VMISS", "VMISS-new")
            update_profile()
            expect("a renamed node: refused, not moved", "none", host="www.example.org")
            open_main()
            tap("应用分流")
            shown = texts()
            check("the page says the node is gone", any("VMISS 已不存在" in t for t in shown), shown)
            shot("missing")
            back()
            subscription.text = PROFILE
            update_profile()
            expect("the node is back, the setting too", "VMISS", host="www.example.org")

            shell(f"am force-stop {PKG}")
            wait_vpn(False)
            open_main()
            tap("点此启动")
            check("starts again", wait_vpn(True))
            expect("after a restart", "VMISS", host="www.example.org")
            set_app("按订阅规则")
            expect("setting taken away", "Taxi-JP-Reality", host="www.example.org")
            set_app("VMISS")

    if PART in ("", "tools"):
        with section("connections"):
            set_app("VMISS")
            linger("www.example.org", 81)
            open_main()
            tap("连接")
            need("www.example.org:81")
            shown = texts()
            shot("connections")
            check("the connection shows its exit", "VMISS" in shown, shown)
            tap("www.example.org:81")
            shown = texts()
            shot("connection")
            check("its details name the setting behind it", any("你的应用设置" in t for t in shown), shown)
            tap("改网站出口")
            shown = texts()
            check("the site is filled in, without an exit", "www.example.org" in shown and "选择出口" in shown, shown)
            tap("选择出口")
            tap("Taxi-JP-Reality")
            tap(OK)
            time.sleep(3)
            shown = texts()
            check("the changed connection is closed", "www.example.org:81" not in shown, shown)
            back()
            expect("the site goes where the connections page sent it", "Taxi-JP-Reality", host="www.example.org")
            linger("www.example.org", 82)
            open_main()
            tap("连接")
            tap("www.example.org:82")
            tap("改网站出口")
            check("the rule there is edited, not doubled", "删除" in texts(), texts())
            tap("删除")
            time.sleep(2)
            back()
            expect("without the site's rule the app's exit counts", "VMISS", host="www.example.org")

    if PART in ("", "keeping"):
        with section("backup"):
            shell("rm -f /sdcard/Download/clash-*.backup")
            settings = shell(f"cat {DATA}/files/routing/*.json")
            open_main()
            tap("设置")
            tap("备份和恢复")
            shot("backup")
            tap("备份")
            fill_passwords("e2e-backup-password", 2)
            shot("backup-password")
            tap(OK)
            tap(re.compile("^(保存|SAVE|Save)$"))
            time.sleep(3)
            file = shell("ls /sdcard/Download/clash-*.backup").strip()
            check("the backup is saved", file.endswith(".backup"), file)
            raw = adb("exec-out", "cat", file, check=False)
            check("it is encrypted", raw.startswith(b"CMFABAK1") and b"e2e-" not in raw, raw[:16])
            check("no copy stays behind", "backup" not in shell(f"ls {DATA}/cache"), shell(f"ls {DATA}/cache"))

            # As after a reinstall.
            shell(f"pm clear {PKG}")
            shell(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
            shell(f"appops set {PKG} ACTIVATE_VPN allow")
            shell(f"cmd locale set-app-locales {PKG} --locales zh-CN")
            time.sleep(2)
            open_main()
            tap("设置")
            tap("备份和恢复")
            tap("恢复")
            time.sleep(2)
            if find(re.compile(r"^clash-.*\.backup$"), 4) is None:
                shot("picker")
                tap(re.compile("根目录|Show roots"))
                tap(re.compile("^(下载|Downloads?|下载内容)$"))
            tap(re.compile(r"^clash-.*\.backup$"))
            fill_passwords("wrong", 1)
            tap(OK)
            check("a wrong password is refused", find("密码不对，或文件已损坏。") is not None, texts())
            fill_passwords("e2e-backup-password", 1)
            tap(OK)
            need(re.compile("包含这些订阅"))
            shot("restore")
            press("恢复")
            time.sleep(4)
            check("the settings are back", shell(f"cat {DATA}/files/routing/*.json") == settings)
            open_main()
            tap("点此启动")
            check("the VPN starts with what was restored", wait_vpn(True), texts())
            expect("after restoring", "VMISS", host="www.example.org")

    if PART in ("", "tools"):
        with section("delay test"):
            set_app("VMISS")
            open_main()
            tap("代理")
            tap("延迟测试")
            time.sleep(8)
            shot("delay")
            back()

    if PART in ("", "tools"):
        with section("log"):
            open_main()
            tap("日志")
            tap("Clash 日志捕捉工具")
            time.sleep(2)
            for _ in range(3):
                tcp("www.example.org")
                tcp("www.example.com")
            time.sleep(1.5)
            shot("log")
            tap("停止并分享")
            text = need(re.compile("分享的日志会遮掉"))
            shot("share")
            check("the capture ends with sharing", text is not None)
            log = shell(f"cat {DATA}/cache/logs/clash-*.log")
            check("the log names app, rule and exit", re.search(r"com\.android\.shell.*www\.example\.org.*ProcessName\(com\.android\.shell\) using VMISS", log) is not None, log[-1500:])
            buttons = [n for n in phone.screen() if n.text == "分享"]
            shell("input tap %d %d" % buttons[-1].at)
            time.sleep(3)
            shot("chooser")
            shared = shell(f"cat {DATA}/cache/share/*.txt")
            check("the copy keeps the sites", "www.example.org" in shared, shared[-500:])
            leaks = [s for s in ("10.0.2.2", "e2e-node-password", "e2e-user-name", "e2e-tunnel-password", "e2e-sub-token") if s in shared]
            check("the copy has no server or password in it", not leaks, leaks)
            options = texts()
            target = next((t for t in ("Messaging", "Messages", "Bluetooth", "Print", "Gmail", "Drive") if t in options), None)
            back()
            check("closing the share sheet keeps the log", shell(f"ls {DATA}/cache/logs").strip().endswith(".log"), shell(f"ls {DATA}/cache/logs"))
            if target:
                tap("分享")
                buttons = [n for n in phone.screen() if n.text == "分享"]
                shell("input tap %d %d" % buttons[-1].at)
                time.sleep(3)
                tap(target)
                time.sleep(3)
                left = shell(f"ls {DATA}/cache/logs").split()
                check("picking an app deletes the log", left and all(f.endswith(".deleted") for f in left), left)
                check("the app still has its copy", bool(shell(f"ls {DATA}/cache/share").strip()))
            else:
                print("no app here takes a file:", options)

    check("the app did not crash", "FATAL EXCEPTION" not in adb("logcat", "-d", "-b", "crash").decode(errors="replace"))


def fill_passwords(text, count):
    time.sleep(1)
    fields = lambda: [n for n in phone.screen() if n.cls == "android.widget.EditText"]
    check(f"asks for a password {count} times", len(fields()) == count, len(fields()))
    for i in range(count):
        # Looked up each time: the keyboard moves the dialog.
        shell("input tap %d %d" % fields()[i].at)
        time.sleep(1)
        write(text)


def update_profile():
    open_main()
    tap("配置")
    row = need("e2e")
    width = max(n.box[2] for n in phone.screen())
    shell(f"input tap {width - 60} {row.at[1] + 20}")  # the row's menu has no name
    time.sleep(1)
    tap("更新")
    time.sleep(5)
    back()


main()
finish()
