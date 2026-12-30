"""Installs the APK on a running emulator and checks routing, logs and the delay
test end to end. The app being routed is Android's own shell (com.android.shell):
its connections are made with `nc`. Usage: run.py <apk> <package> [part [old apk]]:
the parts start afresh, so they can run side by side. The part "upgrade" installs
the old APK first and puts the new one over it, and so does any other that begins
with this word."""
import calendar
import json
import re
import shlex
import subprocess
import sys
import time
import traceback
from contextlib import contextmanager

import phone
from exits import LARGE, LARGE_SIZE, SILENT, Exit, Komari, Sniffer, Subscription, Tailnet, TsubasaExit, Wire
from phone import adb, back, find, hold, need, press, shell, shot, tap, texts, write

APK, PKG = sys.argv[1:3]
PART = sys.argv[3] if len(sys.argv) > 3 else ""
# "nodes-310" and "rest-310" are the same with exits of 310.30, as a VPS has until it is upgraded.
TsubasaExit.binary = "./tsubasa-exit-310-bin" if PART.endswith("-310") else "./tsubasa-exit-bin"
PART = PART.removesuffix("-310")
OLD = sys.argv[4] if len(sys.argv) > 4 else ""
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
  - {name: Down, type: socks5, server: 10.0.2.2, port: 1099, udp: true}
proxy-groups:
  - {name: PROXY, type: select, proxies: [Taxi-JP-Reality, Taxi-JP-Tsubasa, VMISS]}
  - {name: GOOGLE, type: select, proxies: [VMISS, Taxi-JP-Tsubasa, Taxi-JP-Reality]}
rules:
  - IP-CIDR,203.0.113.7/32,DIRECT,no-resolve
  - DOMAIN-SUFFIX,google.com,GOOGLE
  - GEOIP,LAN,DIRECT,no-resolve
  - MATCH,PROXY
"""

JP, QUIC = "Taxi-JP-Tsubasa", "Taxi-JP-Tsubasa-QUIC"
JP_BLOCK = PROFILE[PROFILE.index("tsubasa:"):PROFILE.index("proxies:")]
# Two nodes in one subscription, in the shapes of the real ones. The port one
# listens on is another word for the node in the checks below.
NODES = PROFILE.replace(JP_BLOCK, f"""tsubasa-nodes:
  - name: {JP}
    server: 10.0.2.2:15300
    password: e2e-tunnel-password-a
    listen: 127.0.0.1:7899
    config: |
      [fec]
      enabled = true
      [obfs]
      enabled = true
  - name: {QUIC}
    server: 10.0.2.2:443
    password: e2e-tunnel-password-b
    listen: 127.0.0.1:7900
    config: |
      tun-addr = "10.43.0.2/24"
      transport = "udp"
      look = "quic"
      look-name = "example.com"
      [fec]
      enabled = true
      [streams]
      udp = true
""").replace("proxies: [Taxi-JP-Reality, Taxi-JP-Tsubasa, VMISS]", f"proxies: [{JP}, VMISS, Taxi-JP-Reality, {QUIC}]")

# A tailscale node, let in by the test's own control server.
TAILNET = PROFILE.replace("proxy-groups:", """  - {name: home, type: tailscale, hostname: phone, control-url: "http://10.0.2.2:8900"}
proxy-groups:""").replace("rules:\n", "rules:\n  - IP-CIDR,100.64.0.0/10,home,no-resolve\n")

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


def linger(host, port, seconds=50):
    """Leaves a connection of the shell app open for a while."""
    subprocess.Popen(["adb", "shell", "su shell sh -c " + shlex.quote(f"sleep {seconds} | nc {host} {port}")],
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
    if not any(phone.matches(n, re.compile("^(运行中|已停止)$")) for n in phone.screen()):
        shell("input swipe 500 900 500 1900 300")  # to its top
        time.sleep(1.5)


def go(entry):
    """Opens a page from the main one, which can be longer than the screen."""
    open_main()
    found = find(entry, 3)
    if found is None or found.at[1] > 2050:  # or half of it is under the buttons of the phone
        shell("input swipe 500 1700 500 700 300")
        time.sleep(1.5)
    tap(entry)


def usage(day=None):
    """What the app has written down, by node: up and down."""
    sums = {}
    for name in shell(f"ls {DATA}/files/usage").split():
        if not name.endswith(".json") or day and name != f"{day}.json":
            continue
        for u in json.loads(shell(f"cat {DATA}/files/usage/{name}"))["usage"]:
            up, down = sums.get((u["node"], u["app"]), (0, 0))
            sums[u["node"], u["app"]] = up + u["upload"], down + u["download"]
    return sums


def shell_down(node, day=None):
    return usage(day).get((node, "com.android.shell"), (0, 0))[1]


def large(times=1):
    for _ in range(times):
        as_app(f"(echo hello; sleep 4) | timeout 20 nc -w 8 www.example.org {LARGE} | wc -c")


def today():
    return shell("date +%Y-%m-%d").strip()


def network_app():
    """An app that is listed and shares its identity with no other."""
    for name in re.findall(r"package:(\S+)", shell("pm list packages")):
        about = shell(f"dumpsys package {name}")
        if name not in (PKG, "com.android.shell") and "android.permission.INTERNET: granted=true" in about and "sharedUser" not in about:
            print("the other app is", name)
            return name
    raise AssertionError("no such app")


def set_clock(text):
    """In the phone's own time, which is Taipei's here."""
    seconds = calendar.timegm(time.strptime(text, "%Y-%m-%d %H:%M:%S")) - 8 * 3600
    shell(f"cmd alarm set-time {seconds * 1000}")
    time.sleep(1)


def set_app(exit_text, confirm=False, leave="home"):
    """Sends the shell app to an exit through the app routing page, and leaves it
    as people do: straight to another app, or by going back."""
    open_main()
    tap("应用分流")
    tap("查找")
    write("com.android.shell")
    press("com.android.shell")
    if find(exit_text, 3) is None:
        shell("input swipe 500 1500 500 500 300")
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


def find_below(what):
    if find(what, 2) is None:
        shell("input swipe 500 1500 500 500 300")
    return find(what, 3) is not None


def add_site(site, exit_text):
    open_main()
    tap("网站分流")
    tap("添加网站")
    write(site)
    tap("选择出口")
    find_below(exit_text)
    tap(exit_text)
    tap(OK)
    time.sleep(1.5)
    back()


def running():
    return re.search(r"\btun\d", shell("ip -o link")) is not None  # and not tunl0


def wait_vpn(on, wait=40):
    end = time.time() + wait
    while time.time() < end:
        if running() == on:
            time.sleep(2)
            return True
        time.sleep(1)
    return False


def choose_node(place):
    """Taps a node of the group PROXY on the proxies page, by its place in the
    subscription: the page draws the names itself, so the screen has no text."""
    go("代理")
    tap("PROXY")
    time.sleep(1.5)
    cells = [n for n in phone.screen() if n.cls == "android.view.View" and n.clickable and not n.text and n.box[3] - n.box[1] > 60]
    cells.sort(key=lambda n: (n.box[1], n.box[0]))
    shell("input tap %d %d" % cells[place].at)
    time.sleep(1.5)
    shot(f"chosen-{place}")
    back()


def listens(port):
    """Whether the phone listens on that port of its loopback."""
    return re.search(r"0100007F:%04X 00000000:0000 0A" % port, shell("cat /proc/net/tcp")) is not None


def wires(port):
    """The app's sockets to an exit on that port."""
    return len(re.findall(r"0202000A:%04X" % port, shell("cat /proc/net/udp")))


def notification():
    """The one that stays: its title and what is on its buttons."""
    for _ in range(10):
        time.sleep(1)
        for record in records():
            if "channel=clash_status_channel" in record and (m := re.search(r"android.title=String \((.*)\)", record)) and " · " in m[1]:
                return {"title": m[1], "actions": re.findall(r'^\s*\[\d+\] "(.*)" -> ', record, re.M)}
    return {"title": None, "actions": []}


def notices():
    """The titles of those about the servers."""
    time.sleep(1)
    return [m[1] for r in records() if "channel=server_traffic_channel" in r and (m := re.search(r"android.title=String \((.*)\)", r))]


def login_asked(wait=1):
    """The notification that a node waits for a login, if there is one."""
    end = time.time() + wait
    while True:
        # Android also names the one that rang last, without what is in it.
        found = [r for r in records() if "channel=node_login_channel" in r and "android.title=" in r]
        if found or time.time() > end:
            return re.findall(r"android.(?:title|text)=(?:Spannable)?String \((.*)\)", found[0]) if found else None
        time.sleep(1)


def wait_until(what, seconds):
    end = time.time() + seconds
    while time.time() < end:
        if what():
            return True
        time.sleep(1)
    return False


def use_home():
    """A connection to the tailnet, to a machine that is not there."""
    as_app("(echo hello; sleep 5) | timeout 9 nc -w 7 100.64.0.99 3389")


def records():
    return [r for r in re.split(r"(?=NotificationRecord\()", shell("dumpsys notification --noredact").split("Archive")[0]) if f"pkg={PKG}" in r]


def sleep_phone():
    shell("input keyevent 223")
    time.sleep(2)


def wake_phone():
    shell("input keyevent 224; wm dismiss-keyguard")


def still_notification():
    """Written anew each second it would never be still enough to be looked at."""
    open_main()
    tap("运行中")
    wait_vpn(False)
    go("设置")
    tap("应用")
    tap("显示流量")
    shot("app-settings")
    shown = texts()
    open_main()
    tap("点此启动")
    wait_vpn(True)
    return shown


def open_shade(what):
    """Has the notifications come down, with this one among them."""
    for _ in range(4):
        shell("cmd statusbar expand-notifications")
        time.sleep(2)
        if find(re.compile(what), 2):
            return
        shell("cmd statusbar collapse")
        time.sleep(1)


def open_picker(name=None):
    """Taps the tile in the quick settings, where a user would."""
    shell("cmd statusbar expand-settings")
    time.sleep(2)
    find(re.compile("切换节点"), 10)
    if name:
        shot(name)
    shown = texts()
    tap(re.compile("切换节点"))
    time.sleep(1)
    return shown


def load():
    """How often the app's processes have run, and for how long."""
    turns = ticks = 0
    for pid in shell(f"pidof {PKG}:background").split():
        turns += sum(int(n) for n in re.findall(r"voluntary_ctxt_switches:\s+(\d+)", shell(f"cat /proc/{pid}/task/*/status")))
        stat = shell(f"cat /proc/{pid}/stat").rsplit(")", 1)[1].split()
        ticks += int(stat[11]) + int(stat[12])
    return turns, ticks


def quick(exit):
    """How long after now the first connection has its answer, in seconds."""
    out = as_app("s=$(date +%s%N); (printf 'GET / HTTP/1.0\\r\\n\\r\\n'; sleep 12) | timeout 14 nc -w 12 www.example.com 80 |"
                 " while read -r l || [ -n \"$l\" ]; do case \"$l\" in *EXIT=*) echo \"$l\" $(($(date +%s%N) - s)); break;; esac; done")
    print("the first connection:", repr(out))
    m = re.search(rf"EXIT={re.escape(exit)}\s+(\d+)", out)
    return round(int(m[1]) / 1e9, 2) if m else None


def main():
    vmiss, jp = Exit("VMISS", 1081), Exit("Taxi-JP-Reality", 1082)
    subscription = Subscription(8000)
    subscription.text = NODES if PART in ("nodes", "rest") else TAILNET if PART in ("tailnet", "upgrade-latest") else PROFILE
    tailnet = Tailnet(8900) if subscription.text == TAILNET else None
    # Another provider's: the same node goes by another name.
    second = Subscription(8001)
    second.text = PROFILE.replace("VMISS", "Tokyo")

    with section("install", needed=True):
        adb("root", check=False)
        time.sleep(3)
        adb("wait-for-device")
        shell("cmd alarm set-timezone Asia/Taipei")
        adb("install", "-r", "-g", OLD if PART.startswith("upgrade") else APK, timeout=240)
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
        if PART not in ("nodes", "rest"):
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
        with section("filter"):
            def filtered(name):
                tap("更多")
                tap("按出口筛选")
                tap(name)
                time.sleep(1.5)
                return texts()

            set_app("VMISS")
            open_main()
            tap("应用分流")
            check("with a setting", "com.android.shell" in "".join(filtered("已设置的")) or "Shell" in texts(), texts())
            shown = filtered("未设置的")
            shot("unset")
            check("without: no system apps unless they are shown", "Shell" not in shown and "按订阅规则" not in shown, shown)
            tap("更多")
            tap("显示系统应用")
            time.sleep(1.5)
            shown = texts()
            shot("unset-system")
            check("without: only those", "应用分流：未设置的" in shown and "按订阅规则" in shown and "VMISS" not in shown, shown)
            # One that shares its identity with no other is set alone.
            rows = [shown[i - 1] for i, t in enumerate(shown) if t == "按订阅规则"]
            first = next(name for name in rows if "sharedUser" not in shell(f"dumpsys package {name}"))
            tap(first)
            tap("直连")
            check("it says why the row is gone", find("已设置，不再符合当前的筛选，所以不在列表里了", 5) is not None, texts())
            check("and it is", first not in texts(), (first, texts()))
            check("it is among those with a setting", first in filtered("已设置的"), texts())
            tap(first)
            tap("按订阅规则")
            time.sleep(1)
            filtered("全部应用")
            tap("更多")
            tap("显示系统应用")
            back()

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

    if PART in ("", "copying"):
        with section("copying the settings to another profile"):
            def files():
                return {n: shell(f"cat {DATA}/files/routing/{n}") for n in shell(f"ls {DATA}/files/routing").split()}

            def copy_to(name):
                open_main()
                tap("应用分流")
                tap("更多")
                tap("拷贝到其他配置")
                if name:
                    tap(name)
                    time.sleep(1.5)

            def choose(name):
                open_main()
                tap("配置")
                tap(name)
                time.sleep(1)
                back()
                time.sleep(3)

            set_app("VMISS")
            add_site("example.com", "Taxi-JP-Reality")
            before = files()
            check("one profile has settings", len(before) == 1, before)
            copy_to(None)
            check("without another profile it says so", find("还没有其他配置，请先添加并保存新订阅", 5) is not None, texts())

            shell(f"am start -W -a android.intent.action.VIEW -d 'clash://install-config?name=second&url=http%3A%2F%2F10.0.2.2%3A8001%2Fsub' {PKG}")
            tap("保存")
            time.sleep(4)
            copy_to("second")
            shown = texts()
            shot("copy")
            check("it says what is copied and where", "拷贝到「second」" in shown and any("会拷贝 1 个应用的设置" in t for t in shown), shown)
            check("the site goes along", need(re.compile("^网站分流也拷贝（1 条）")).checked, shown)
            row = "VMISS（1 个应用）→ %s"
            check("the node it lacks is named", row % "选择出口" in shown, shown)
            check("the one it has is not", not any("Taxi-JP-Reality" in t for t in shown), shown)
            check("there is no copying before one is chosen", not need("拷贝").enabled)
            tap(row % "选择出口")
            shown = texts()
            check("the exits are the other profile's", "Tokyo" in shown or find_below("Tokyo"), shown)
            tap("Tokyo")
            time.sleep(1)
            check("the replacement is shown", find(row % "Tokyo", 5) is not None, texts())
            shot("copy-chosen")
            tap("拷贝")
            check("it says that it is done", find("已拷贝到「second」，切换到那个配置后生效", 5) is not None, texts())

            after = files()
            added = [n for n in after if n not in before]
            check("this profile's settings are as they were", all(after.get(n) == t for n, t in before.items()), after)
            check("the other one has its own", len(added) == 1, after)
            copied = json.loads(after[added[0]])
            check("the app goes to the replacement", copied["apps"]["com.android.shell"]["target"] == {"type": "proxy", "name": "Tokyo"}, copied)
            check("the site keeps its exit", [(s["value"], s["target"]["name"]) for s in copied["sites"]] == [("example.com", "Taxi-JP-Reality")], copied)
            expect("this profile still decides", "VMISS", ("tcp",), "www.example.org")

            choose("second")
            expect("the other profile: the app", "VMISS", host="www.example.org")  # the exit on that port
            expect("the other profile: the site", "Taxi-JP-Reality")
            open_main()
            tap("应用分流")
            check("its page shows the replacement", "Tokyo" in texts(), texts())

            choose("e2e")
            set_app("直连")
            before = files()
            copy_to("second")
            shown = texts()
            shot("copy-again")
            check("it says what changes there", any("那里已经设了 1 个应用，其中 1 个会被改掉" in t for t in shown), shown)
            check("and what does not", any("那里已经有 1 条网站规则，其中 0 条会被改掉" in t for t in shown), shown)
            check("nothing is missing now", not any("那里没有这些出口" in t for t in shown) and need("拷贝").enabled, shown)
            tap("取消")
            time.sleep(1.5)
            check("cancelling changes nothing", files() == before, files())
            copy_to("second")
            tap(re.compile("^网站分流也拷贝"))
            tap("拷贝")
            time.sleep(1.5)
            copied = json.loads(files()[added[0]])
            check("the app is changed there", copied["apps"]["com.android.shell"]["target"]["type"] == "direct", copied)
            check("the site there stays", len(copied["sites"]) == 1, copied)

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

    if PART == "nodes":
        exit_a = TsubasaExit(JP, 15300, "e2e-tunnel-password-a")
        exit_b = TsubasaExit(QUIC, 443, "e2e-tunnel-password-b", "quic")
        exit_a.start()
        exit_b.start()
        sniffer = Sniffer(15300, 443)

        def upload(exit):
            """A megabyte, by which the datagrams come to be as long as they get."""
            said = as_app("head -c 1100000 /dev/zero | timeout 25 nc -w 10 www.example.org 90")
            check(f"an upload by {exit}", f"EXIT={exit}" in said, said[-300:])

        with section("two tsubasa nodes"):
            check("both listen", listens(7899) and listens(7900), shell("cat /proc/net/tcp"))
            check("neither has a tunnel before it is used", wires(15300) == wires(443) == 0, (wires(15300), wires(443)))
            tun = shell("ip -o link show type tun")
            expect("the first of the group", JP, ("tcp",))
            check("the other has still no tunnel", wires(15300) > 0 and wires(443) == 0, (wires(15300), wires(443)))
            hits = subscription.hits
            choose_node(3)
            expect("the second, chosen on the proxies page", QUIC)
            check("its exit was asked", any(l.startswith("dial tcp www.example.com:80") for l in exit_b.seen), exit_b.seen)
            choose_node(0)
            expect("and back", JP, ("tcp",))
            check("the VPN is the same and nothing was fetched again",
                  shell("ip -o link show type tun") == tun and subscription.hits == hits, shell("ip -o link show type tun"))

        with section("an app and a site to the second node"):
            set_app(QUIC)
            expect("the app", QUIC, ("tcp",))
            set_app("按订阅规则")
            expect("without its setting", JP, ("tcp",))

        with section("a tunnel that is not used is closed"):
            choose_node(0)
            expect("the first carries", JP, ("tcp",))
            for _ in range(12):  # a minute after its last connection
                if wires(443) == 0:
                    break
                time.sleep(15)
            check("the second has let go of its tunnel", wires(443) == 0, wires(443))
            check("and goes on listening", listens(7900))
            choose_node(3)
            expect("it comes back when it is used", QUIC, ("tcp",))

        with section("one node fails, the other does not"):
            exit_b.stop()
            expect("the dead one carries nothing, by no other way", "none", ("tcp",))
            set_app("VMISS")
            expect("a plain node beside it", "VMISS", ("tcp",))
            set_app("按订阅规则")
            choose_node(0)
            expect("the other tsubasa node", JP, ("tcp",))
            exit_b.start()
            time.sleep(12)
            choose_node(3)
            expect("it is back, by itself", QUIC, ("tcp",))

        with section("a subscription that is wrong"):
            subscription.text = NODES.replace("127.0.0.1:7900", "127.0.0.1:7899")
            update_profile()
            shot("refused")
            shown = texts()
            check("the file is still the good one", "127.0.0.1:7900" in shell(f"cat {DATA}/files/imported/*/config.yaml"), shown)
            check("the VPN is still on", running(), shown)
            open_main()
            expect("the nodes go on", QUIC, ("tcp",))
            subscription.text = NODES
            update_profile()
            expect("the good one again", QUIC, ("tcp",))

        with section("a node taken out and put back"):
            subscription.text = NODES[:NODES.index(f"  - name: {QUIC}")] + NODES[NODES.index("proxies:\n"):].replace(f", {QUIC}", "")
            update_profile()
            time.sleep(2)
            check("its port is free", listens(7899) and not listens(7900), shell("cat /proc/net/tcp"))
            expect("the one that stays", JP, ("tcp",))
            subscription.text = NODES
            update_profile()
            time.sleep(2)
            check("both listen again", listens(7899) and listens(7900), shell("cat /proc/net/tcp"))
            choose_node(3)
            expect("the one put back", QUIC, ("tcp",))

        with section("another network"):
            network = lambda: shell("dumpsys connectivity | grep 'Active default network'").strip().split()[-1]
            before = network()
            shell("svc data enable; svc wifi disable")
            for _ in range(15):
                time.sleep(3)
                if network() not in (before, "none"):
                    break
            print("networks:", before, "->", network())
            if network() not in (before, "none"):
                expect("over to mobile data", QUIC, ("tcp",))
            else:  # the emulator has not always a second one
                expect("with no network at all", "none", ("tcp",))
            shell("svc wifi enable")
            time.sleep(15)
            expect("with Wi-Fi again", QUIC, ("tcp",))

        with section("the VPN off and on"):
            open_main()
            tap("运行中")
            check("the VPN stops", wait_vpn(False), texts())
            time.sleep(3)
            check("no port and no tunnel is left", not listens(7899) and not listens(7900) and wires(15300) == wires(443) == 0,
                  (listens(7899), listens(7900), wires(15300), wires(443)))
            open_main()
            tap("点此启动")
            check("the VPN starts again", wait_vpn(True), texts())
            expect("the choice is kept", QUIC, ("tcp",))

        with section("on the wire"):
            choose_node(0)
            upload(JP)
            choose_node(3)
            upload(QUIC)
            obfs, quic = sniffer.of(15300), sniffer.of(443)
            print("from the phone, obfs:", obfs, "quic:", quic)
            check("many datagrams were looked at", obfs["n"] > 500 and quic["n"] > 500, (obfs, quic))
            check("none begins as a TLS record", obfs["records"] == quic["records"] == 0, (obfs, quic))
            check("nor do many begin alike", obfs["first"] < obfs["n"] / 10, obfs)
            check("under the QUIC look none is longer than a browser's", quic["longest"] <= 1250, quic)

        with section("the old form, on the new app"):
            subscription.text = PROFILE.replace("e2e-tunnel-password", "e2e-tunnel-password-a").replace(
                "proxies: [Taxi-JP-Reality, ", "proxies: [").replace(JP_BLOCK.strip().splitlines()[-1].replace("e2e-tunnel-password", "e2e-tunnel-password-a"),
                '  password: "e2e-tunnel-password-a"\n  config: |\n    [fec]\n    enabled = true\n    [obfs]\n    enabled = true\n    prefix = "tls"')
            update_profile()
            time.sleep(2)
            check("it listens where it always did", listens(7899) and not listens(7900), shell("cat /proc/net/tcp"))
            before = sniffer.of(15300)
            expect("one tsubasa block", JP, ("tcp",))
            after = sniffer.of(15300)
            print("from the phone, with the prefix:", before, after)
            # An exit without the prefix takes it. It is what the profile says, and is seen.
            check("with prefix = \"tls\" each begins as a TLS record", 0 < after["n"] - before["n"] == after["records"] - before["records"], (before, after))

        log = "\n".join(l for l in adb("logcat", "-d").decode(errors="replace").splitlines() if " ClashMetaForAndroid" in l)
        told = [l for l in log.splitlines() if "[TSUBASA]" in l]
        print("\n".join(told[:60]))
        check("the log has no password", "e2e-tunnel-password" not in log and "e2e-sub-token" not in log,
              [l for l in log.splitlines() if "e2e-tunnel-password" in l or "e2e-sub-token" in l][:5])
        # A look for the network can be under way as the VPN goes off: that socket
        # is refused too, rightly, within a moment of its node being stopped, before or after.
        def moment(line):
            h, m, s = line.split()[1].split(":")
            return int(h) * 3600 + int(m) * 60 + float(s)

        stops = [moment(l) for l in told if l.endswith(": stopped")]
        refused = [l for l in told if "protect refused" in l and not any(abs(moment(l) - s) < 1 for s in stops)]
        check("no socket was refused by the VPN", not refused, refused[:5])

    if PART in ("", "tools"):
        with section("connections"):
            set_app("VMISS")
            linger("www.example.org", 81)
            go("连接")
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
            go("连接")
            tap("www.example.org:82")
            tap("改网站出口")
            check("the rule there is edited, not doubled", "删除" in texts(), texts())
            tap("删除")
            time.sleep(2)
            back()
            expect("without the site's rule the app's exit counts", "VMISS", host="www.example.org")

    if PART in ("", "tools"):
        with section("closed connections"):
            set_app("VMISS")
            as_app("(echo hello; sleep 2) | timeout 9 nc -w 4 www.example.org 83")
            as_app(f"(echo hello; sleep 2) | timeout 9 nc -w 4 www.example.org {SILENT}")
            set_app("Down")
            as_app("(echo hello; sleep 2) | timeout 9 nc -w 4 www.example.org 84")
            set_app("拒绝")
            for _ in range(3):
                as_app("(echo hello; sleep 1) | timeout 5 nc -w 2 www.example.org 85")
            go("连接")
            tap("已断开")
            time.sleep(2)
            shown = texts()
            shot("closed")

            def row(port):
                at = shown.index(f"www.example.org:{port}")
                return shown[at:at + 4]

            check("a closed one has its exit and traffic", "VMISS" in row(83) and re.search(r"断开 · TCP · ↑ 6 Bytes · ↓ \d", row(83)[3]) is not None, shown)
            check("one without an answer says so", "没有收到任何数据" in row(SILENT)[3], shown)
            check("a failed one says why", "Down" in row(84) and "连接失败：对方拒绝连接" in row(84)[3], shown)
            check("a rejected one is one row", "被规则拒绝（3 次）" in row(85)[3] and shown.count("www.example.org:85") == 1, shown)
            tap("www.example.org:84")
            shown = texts()
            shot("closed-one")
            check("its details have the core's own words", any("原始错误" in t and "refused" in t for t in shown), shown)
            check("there is nothing to disconnect", "断开" not in shown, shown)
            tap("改应用出口")
            tap("VMISS")
            time.sleep(2)
            tap("正在用")
            time.sleep(1.5)
            check("the closed ones are not among the open", "www.example.org:84" not in texts(), texts())
            back()
            expect("the exit set from a closed connection counts", "VMISS", ("tcp",), "www.example.org")

    if PART in ("", "keeping"):
        with section("backup"):
            shell("rm -f /sdcard/Download/clash-*.backup")
            settings = shell(f"cat {DATA}/files/routing/*.json")
            go("设置")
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
            go("设置")
            tap("备份和恢复")
            tap("恢复")
            time.sleep(2)
            pick_file(re.compile(r"^clash-\d.*\.backup$"), "^(下载|Downloads?|下载内容)$")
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

    if PART in ("", "keeping"):
        with section("automatic backup"):
            folder = "/sdcard/Documents/Clash"
            shell(f"rm -rf {folder}; mkdir -p {folder}")
            files = lambda: shell(f"ls {folder}").split()
            go("设置")
            tap("备份和恢复")
            shot("auto-off")
            press("自动备份")
            choose_folder()
            fill_passwords("e2e-auto-password", 2)
            tap(OK)
            check("it says that one was saved", find("备份已保存") is not None, texts())
            shown = texts()
            shot("auto-on")
            check("the page names the folder", "Documents/Clash" in shown, shown)
            check("there is one", len(files()) == 1 and files()[0].startswith("clash-auto-"), files())
            raw = adb("exec-out", "cat", f"{folder}/{files()[0]}", check=False)
            check("it is encrypted", raw.startswith(b"CMFABAK2") and b"e2e-" not in raw, raw[:16])
            check("the password is not kept on the phone", not shell(f"grep -rl e2e-auto-password {DATA}").strip(), shell(f"grep -rl e2e-auto-password {DATA}"))

            shell("input keyevent 3")
            time.sleep(6)
            update_profile()
            shell("input keyevent 3")
            time.sleep(6)
            check("without a change there is no other, nor after an update", len(files()) == 1, files())
            set_app("直连")
            time.sleep(8)
            check("a change is saved when the app is left", len(files()) == 2, files())
            settings = shell(f"cat {DATA}/files/routing/*.json")

            go("设置")
            tap("备份和恢复")
            for _ in range(10):
                tap("现在存一份")
                time.sleep(3.5)
            check("ten are kept", len(files()) == 10, files())
            newest = files()[-1]

            shell(f"rm -rf {folder}.away; mv {folder} {folder}.away")
            set_app("拒绝")
            time.sleep(8)
            open_main()
            check("the main page says when it did not work", find("自动备份没有存成", 5) is not None, texts())
            shot("auto-failed")
            tap("查看")
            time.sleep(1.5)
            shown = texts()
            check("and the backup page why", any("文件夹打不开了" in t for t in shown), shown)
            shell(f"mv {folder}.away {folder}")
            # The picker shows only a few of them at once.
            shell(f"cd {folder} && ls | grep -v {newest} | xargs rm")

            tap("恢复")
            time.sleep(2)
            pick_file(newest)
            fill_passwords("e2e-auto-password", 1)
            tap(OK)
            need(re.compile("包含这些订阅"))
            press("恢复")
            time.sleep(5)
            check("an automatic one can be restored with the password", shell(f"cat {DATA}/files/routing/*.json") == settings, shell(f"cat {DATA}/files/routing/*.json"))
            wait_vpn(True)

    if PART in ("", "usage"):
        with section("usage"):
            set_app("VMISS")
            day = today()
            large(2)
            tcp("www.example.org")
            go("流量统计")
            time.sleep(6)
            shown = texts()
            shot("usage")
            down = shell_down("VMISS", day)
            check("the large files are counted once each", 2 * LARGE_SIZE <= down < 2 * LARGE_SIZE + 20_000, usage())
            check("the page has the node and the app", "VMISS" in shown and "Shell" in shown and any("今天" in t for t in shown), shown)
            check("the page shows how much", any(re.match(r"5\.7\d MiB", t) for t in shown), shown)
            press("VMISS")
            shown = texts()
            shot("usage-node")
            check("a node says for which app", any(re.search(r"Shell：5\.7\d MiB", t) for t in shown), shown)
            tap(OK)

            before = usage()
            shell(f"am force-stop {PKG}")
            wait_vpn(False)
            open_main()
            tap("点此启动")
            wait_vpn(True)
            large()
            go("流量统计")
            time.sleep(3)
            check("it goes on after the app was stopped", 3 * LARGE_SIZE <= shell_down("VMISS", day) < 3 * LARGE_SIZE + 40_000, (before, usage()))

        with section("usage: the phone restarts"):
            large()
            # At once, before the next time it writes by itself.
            shell("svc power reboot")
            time.sleep(15)
            adb("wait-for-device", timeout=240)
            for _ in range(80):
                if shell("getprop sys.boot_completed").strip() == "1":
                    break
                time.sleep(3)
            time.sleep(10)
            adb("root", check=False)
            time.sleep(3)
            adb("wait-for-device")
            shell("input keyevent 82")
            check("nothing is lost", shell_down("VMISS", day) >= 4 * LARGE_SIZE, usage())
            shell(f"appops set {PKG} ACTIVATE_VPN allow")
            shell("cmd alarm set-timezone Asia/Taipei")
            open_main()
            if not running():
                tap("点此启动")
            check("the VPN starts after the restart", wait_vpn(True), texts())
            expect("after the restart", "VMISS", ("tcp",), "www.example.org")

        with section("usage: over midnight and the end of a month"):
            shell("settings put global auto_time 0")
            set_clock("2027-01-31 23:59:10")
            large()
            shell("sleep 50")
            time.sleep(5)
            large(2)
            go("流量统计")
            time.sleep(6)
            check("the old day has its part", LARGE_SIZE <= shell_down("VMISS", "2027-01-31") < 2 * LARGE_SIZE, usage("2027-01-31"))
            check("and the new one the rest", 2 * LARGE_SIZE <= shell_down("VMISS", "2027-02-01") < 3 * LARGE_SIZE, usage("2027-02-01"))
            shown = texts()
            shot("usage-new-day")
            check("the page is on the new day", any("2月1日" in t and "今天" in t for t in shown), shown)
            tap("按月")
            time.sleep(1.5)
            shown = texts()
            check("the new month has only the new day", any("2027年2月" in t for t in shown) and any(re.match(r"5\.7\d MiB", t) for t in shown), shown)
            tap("往前")
            time.sleep(1.5)
            shot("usage-month")
            shown = texts()
            check("the month before is there", any("2027年1月" in t for t in shown) and any(re.match(r"2\.8\d MiB", t) for t in shown), shown)
            shell("input swipe 500 1700 500 500 300")
            time.sleep(1)
            tap("1月31日")
            time.sleep(1.5)
            shown = texts()
            check("a day of the month opens", any("2027年1月31日" in t for t in shown), shown)

    if PART in ("", "quick"):
        with section("the notification switches nodes"):
            shown = still_notification()
            check("the new settings are there", "熄屏省电" in shown and "添加「切换节点」快捷开关" in shown, shown)

            told = notification()
            check("it names the profile and the node", told["title"] == "e2e · Taxi-JP-Reality", told)
            check("it has the others on its buttons", told["actions"] == ["Taxi-JP-Tsubasa", "VMISS"], told)

            shell("input keyevent 3")
            open_shade("e2e · ")
            if find("VMISS", 2) is None:  # folded up
                at = need(re.compile("e2e · ")).at
                shell("input swipe %d %d %d %d 400" % (*at, at[0], at[1] + 500))
                time.sleep(1.5)
            shot("notification")
            tap("VMISS")
            time.sleep(1)
            shot("notification-switched")
            shell("cmd statusbar collapse")
            expect("a tap in the notification", "VMISS", ("tcp",))
            told = notification()
            check("it names the new node", told["title"] == "e2e · VMISS" and told["actions"] == ["Taxi-JP-Reality", "Taxi-JP-Tsubasa"], told)

        with section("the tile switches nodes"):
            tile = f"{PKG}/com.github.kr328.clash.NodeTileService"
            shell(f"cmd statusbar add-tile {tile}")
            time.sleep(2)
            tiles = shell("settings get secure sysui_qs_tiles").strip()
            check("the tile can be added", tile in tiles, tiles)
            # On one page with few others: the pages do not always take a swipe.
            shell(f"settings put secure sysui_qs_tiles 'custom({tile}),internet,bt,flashlight'")
            time.sleep(3)
            # Over another app, which is there again after it.
            shell("am start -W -a android.settings.SETTINGS")
            time.sleep(1)
            shown = open_picker("tile")
            check("the tile names the node", any("VMISS" in t for t in shown), shown)
            need("Taxi-JP-Reality")
            shown = texts()
            shot("picker-nodes")
            check("it lists the nodes of the group", all(n in shown for n in ("PROXY", "VMISS", "Taxi-JP-Tsubasa", "Taxi-JP-Reality")), shown)
            tap("Taxi-JP-Reality")
            time.sleep(1.5)
            top = shell("dumpsys activity activities | grep -m1 topResumedActivity")
            check("the other app is in front again", "com.android.settings" in top, top)
            expect("a node from the tile", "Taxi-JP-Reality", ("tcp",))
            told = notification()
            check("the notification goes along", told["title"] == "e2e · Taxi-JP-Reality", told)

            open_picker()
            tap("换一个策略组")
            tap("GOOGLE")
            time.sleep(1)
            shot("picker-group")
            tap("Taxi-JP-Reality")
            time.sleep(1.5)
            expect("a node in another group", "Taxi-JP-Reality", ("tcp",), "www.google.com")
            told = notification()
            check("that group is the one to switch from now on", "VMISS" in told["actions"], told)
            open_picker()
            tap("换一个策略组")
            tap("PROXY")
            tap("VMISS")
            time.sleep(1.5)

        with section("what is set for an app stays"):
            set_app("Taxi-JP-Reality")
            expect("the app has its own", "Taxi-JP-Reality", ("tcp",), "www.example.org")
            choose_node(0)
            open_picker()
            tap("VMISS")
            expect("and keeps it through a switch", "Taxi-JP-Reality", ("tcp",), "www.example.org")
            set_app("按订阅规则")
            expect("without it the switch counts", "VMISS", ("tcp",), "www.example.org")

        with section("the choice is kept"):
            shell(f"am force-stop {PKG}")
            wait_vpn(False)
            go("设置")
            tap("应用")
            tap("显示流量")
            open_main()
            tap("点此启动")
            wait_vpn(True)
            expect("after a restart", "VMISS", ("tcp",))
            told = notification()
            check("the notification with the traffic has the same", told["title"] == "e2e · VMISS" and len(told["actions"]) == 2, told)
            open_main()
            tap("运行中")
            wait_vpn(False)
            time.sleep(1)
            open_picker()
            time.sleep(3)
            top = shell("dumpsys activity activities | grep -m1 topResumedActivity")
            check("without a VPN the tile opens nothing", "NodeSwitchActivity" not in top, top)
            open_main()
            tap("点此启动")
            wait_vpn(True)

    if PART in ("", "servers"):
        with section("traffic of the servers"):
            key = "kmr_e2e_nodes_read_key"
            komari = Komari(25774, key)
            go("VPS 流量")
            shot("servers-empty")
            check("nothing is asked before it is set up", not komari.asked, komari.asked)

            def set_up(typed):
                tap("地址")
                time.sleep(1)
                write("http://10.0.2.2:25774")
                press(OK)
                tap(re.compile("(?i)^仍用 http$"))
                time.sleep(1)
                write(typed)
                shot("servers-key")
                press(OK)
                time.sleep(3)

            set_up("wrong")
            shown = texts()
            shot("servers-refused")
            check("a wrong key is told", any("不认这个密钥" in t for t in shown), shown)

            tap("API 密钥")
            time.sleep(1)
            write(key)
            press(OK)
            time.sleep(3)
            shown = texts()
            shot("servers")
            check("all three are there", all(n in shown for n in komari.nodes), shown)
            check("with what they used, up and down together", "85%" in shown and "32%" in shown, shown)
            check("and the limits set there", sum("双向已用" in t for t in shown) == 2 and any("没有设上限" in t for t in shown), shown)
            check("http is told", any("密钥没有加密" in t for t in shown), shown)
            check("a key that only reads is no reason to warn", not any("权限比读取多" in t for t in shown), shown)
            told = notices()
            check("one is close to its limit, and that is told", told == ["vmiss-la 流量已用 85%"], told)
            asked = set(komari.asked)
            check("nothing but reading was asked", asked == {"GET /api/nodes", "POST /api/rpc2"}, asked)

            komari.scopes.add("terminal:access")
            tap("立即刷新")
            time.sleep(3)
            check("a key that can do more is told", any("权限比读取多" in t for t in texts()), texts())
            komari.version = "1.6.2"
            tap("立即刷新")
            time.sleep(3)
            shot("servers-warning")
            check("so is one from before 1.7.0", any("什么都能做" in t for t in texts()), texts())
            komari.version, komari.scopes = "1.7.0", {"nodes:read"}

            tap("bench-box")
            time.sleep(1)
            write("3")
            press(OK)
            time.sleep(3)
            shown = texts()
            shot("servers-own-limit")
            check("a limit of one's own", "100%" in shown, shown)
            check("and it is told too", "bench-box 流量已用完" in notices(), notices())

            # The screen comes on, longer than half an hour later.
            komari.nodes["vmiss-la"][3] = 660
            shell("input keyevent 3")
            seen = len(komari.asked)
            sleep_phone()
            shell("settings put global auto_time 0")
            shell(f"cmd alarm set-time {(int(shell('date +%s')) + 3000) * 1000}")
            time.sleep(20)
            check("nothing is asked with the screen off", len(komari.asked) == seen, komari.asked[seen:])
            wake_phone()
            looked = wait_until(lambda: len(komari.asked) > seen, 40)
            check("it looks by itself", looked, (komari.asked[seen:], shell("date; dumpsys power | grep mWakefulness=")))
            check("the next level is told", wait_until(lambda: "vmiss-la 流量已用 96%" in notices(), 10), notices())
            seen = len(komari.asked)
            sleep_phone()
            wake_phone()
            time.sleep(4)
            check("not again right after", len(komari.asked) == seen, komari.asked[seen:])
            shell("cmd statusbar expand-notifications")
            time.sleep(2)
            shot("servers-notice")
            shell("cmd statusbar collapse")

            kept = shell(f"ls -l {DATA}/no_backup/komari.json")
            check("its file is the app's alone", kept.startswith("-rw-------"), kept)
            check("the key is nowhere else", shell(f"grep -rl {key} {DATA}").split() == [f"{DATA}/no_backup/komari.json"], shell(f"grep -rl {key} {DATA}"))
            log = adb("logcat", "-d").decode(errors="replace")
            check("nor in the log", key not in log)

            go("VPS 流量")
            if find("删除这个 Komari", 2) is None:
                shell("input swipe 500 1500 500 500 300")
            tap("删除这个 Komari")
            tap("删除")
            time.sleep(2)
            check("deleted, the file is gone", "No such file" in shell(f"ls {DATA}/no_backup/komari.json 2>&1"))
            check("and so are the notifications", not notices(), notices())

    if PART == "rest":
        wire = Wire(15300, 15310)
        exit_a = TsubasaExit(JP, 15310, "e2e-tunnel-password-a")
        exit_a.start()

        def busy(seconds):
            """What the app does in that time: how often it wakes the radio, and by the second its
            datagrams, turns of its threads and ticks of the processor."""
            bursts, before = wire.bursts, (wire.count, *load())
            time.sleep(seconds)
            return wire.bursts - bursts, [round((b - a) / seconds, 2) for a, b in zip(before, (wire.count, *load()))]

        with section("the screen goes off"):
            shell("dumpsys battery unplug")
            expect("the tunnel carries", JP, ("tcp",))
            linger("www.example.net", 81, 900)  # as a messenger's does, so that the tunnel stays
            shell("input keyevent 3")
            time.sleep(10)
            woke_on, on = busy(45)
            sleep_phone()
            time.sleep(15)
            woke_off, off = busy(70)
            print("per second: datagrams, turns, ticks. On:", on, "off:", off, "The radio, on:", woke_on, "in 45 s, off:", woke_off, "in 70 s")
            # Every 15 s with the screen on, every 44 to 55 s with it off. A question takes a few
            # datagrams with one exit and two with another, so they are not what is counted.
            check("the radio is woken every three quarters of a minute", woke_off <= 2, (woke_on, woke_off))
            # tsubasa 310 made some 300 a second with the screen on and 17 with it off. 313 waits
            # to be woken where that looked by the clock.
            check("hardly a turn with the screen off", off[1] < min(25, on[1]), (on, off))
            check("few with it on", on[1] < 150, (on, off))
            check("the tunnel is still there", wires(15300) > 0, wires(15300))
            expect("it still carries with the screen off", JP, ("tcp",))

        with section("the screen comes on"):
            time.sleep(20)
            wake_phone()
            took = quick(JP)
            check("at once", took is not None and took < 2, took)

            sleep_phone()
            time.sleep(10)
            wire.forget()
            time.sleep(5)
            wake_phone()
            took = quick(JP)
            check("also when the router forgot the phone", took is not None and took < 4, took)

            sleep_phone()
            time.sleep(10)
            exit_a.stop()
            exit_a.start()
            time.sleep(5)
            wake_phone()
            # What was in the old one's tunnel finds out by waiting, awake or not.
            expect("and carries again when the exit began anew", JP, ("tcp",))

        with section("the switch"):
            go("设置")
            tap("应用")
            tap("熄屏省电")
            shot("rest-off")
            expect("the tunnel carries", JP, ("tcp",))
            linger("www.example.net", 81, 200)
            shell("input keyevent 3")
            sleep_phone()
            time.sleep(10)
            woke, kept = busy(45)
            print("per second, switched off:", kept, "the radio:", woke, "in 45 s")
            check("switched off, it goes on as with the screen on", woke >= 2, (woke_on, woke, kept))
            # The setting began the node anew, over a connection that was open. An exit of 310 goes on
            # asking after it for a while, once a second, whoever its client was: the app with 310.30
            # in it was asked the same, and there is nothing a client can do. One of 313 does not.
            if "310" not in TsubasaExit.binary:
                check("and no more than that", woke <= 8, (woke_on, woke, kept))
            wake_phone()

    if PART == "tailnet":
        def link():
            """What the dialog has, opened from the main page."""
            open_main()
            tap("Tailscale 需要登录")
            shown = need(re.compile("http://10.0.2.2:8900/auth/"))
            return re.search(r"http://\S+", shown.text)[0]

        with section("tailscale asks for a login"):
            still_notification()
            told = login_asked(40)
            check("a notification says so before anyone uses the node", told is not None and told[0] == "Tailscale 需要登录" and "home" in told[1], told)
            time.sleep(6)  # it comes down over the top of the screen first
            open_main()
            shown = texts()
            shot("login-card")
            check("so does the main page", "Tailscale 需要登录" in shown and any("「home」" in t for t in shown), shown)
            first = link()
            shot("login-dialog")
            tap("复制链接")
            time.sleep(1)
            check("copying closes it", find(re.compile("复制链接"), 1) is None, texts())
            expect("the other nodes are as before", "Taxi-JP-Reality", ("tcp",))
            use_home()
            go("连接")
            tap("已断开")
            time.sleep(2)
            shown = texts()
            shot("login-failed")
            at = shown.index("100.64.0.99:3389")
            check("a connection says why it failed", "Tailscale 还没登录" in shown[at + 3], shown[at:at + 4])
            back()

        with section("the link in a log"):
            go("日志")
            tap("Clash 日志捕捉工具")
            time.sleep(2)
            shell("input keyevent 3")
            update_profile()
            check("asked again after an update", login_asked(30) is not None)
            time.sleep(6)
            second = link()
            check("with the link of now", second != first, (first, second))
            back()
            open_main()
            go("日志")
            time.sleep(1)
            tap("停止并分享")
            need(re.compile("分享的日志会遮掉"))
            log = shell(f"cat {DATA}/cache/logs/clash-*.log")
            check("the log on the phone has the link", second in log, log[-1500:])
            buttons = [n for n in phone.screen() if n.text == "分享"]
            shell("input tap %d %d" % buttons[-1].at)
            time.sleep(3)
            shared = shell(f"cat {DATA}/cache/share/*.txt")
            check("the shared one has not", "[Tailscale](home)" in shared and second.rsplit("/", 1)[1] not in shared, shared[-1500:])
            back(2)

        with section("the login"):
            open_shade("Tailscale 需要登录")
            shot("login-notification")
            check("the notification has a button for it", "打开登录页" in "".join(r for r in records() if "channel=node_login_channel" in r), records())
            if find("打开登录页", 2) is None:
                tap(re.compile("Tailscale 需要登录"))  # the dialog has the same button
            tap("打开登录页")
            check("the button opens the page in the browser", wait_until(lambda: tailnet.logins == 1, 40), (tailnet.logins, texts()))
            check("the notification goes", wait_until(lambda: login_asked() is None, 20), login_asked())
            shell("input keyevent 3")
            open_main()
            check("the main page is as before", "Tailscale 需要登录" not in texts(), texts())
            nodes = tailnet.nodes()

        with section("the login lasts"):
            update_profile()
            use_home()
            check("over an update", login_asked(8) is None, login_asked())
            shell(f"am force-stop {PKG}")
            wait_vpn(False)
            open_main()
            tap("点此启动")
            wait_vpn(True)
            use_home()
            check("over a restart", login_asked(8) is None, login_asked())
            check("as the same machine", tailnet.nodes() == nodes, (nodes, tailnet.nodes()))

        with section("the login runs out"):
            tailnet.expire()
            check("asked again", login_asked(40) is not None)
            time.sleep(6)
            tailnet.login(link())
            check("until the next login", wait_until(lambda: login_asked() is None, 20), login_asked())
            back()

        with section("without the node"):
            shell(f"am force-stop {PKG}")
            wait_vpn(False)
            shell(f"rm -rf {DATA}/files/clash/tailscale")
            open_main()
            tap("点此启动")
            wait_vpn(True)
            check("a new phone asks", login_asked(40) is not None)
            time.sleep(6)
            subscription.text = PROFILE
            update_profile()
            check("nothing is asked once it is gone", wait_until(lambda: login_asked() is None, 10), login_asked())
            open_main()
            check("nor on the main page", "Tailscale 需要登录" not in texts(), texts())

    if PART == "upgrade-latest":
        with section("before the upgrade: a login to tailscale", needed=True):
            use_home()  # the old one starts the node only then, and tells the log
            found = None
            for _ in range(20):
                if found := re.search(r"go to: (http://\S+)", adb("logcat", "-d").decode(errors="replace")):
                    break
                time.sleep(1)
            tailnet.login(found[1])
            state = f"cat {DATA}/files/clash/tailscale/tailscaled.state"
            check("before: logged in", wait_until(lambda: "_profiles" in shell(state) and "profile-" in shell(state), 20), shell(state)[:300])
            time.sleep(3)
            nodes = tailnet.nodes()

    if PART.startswith("upgrade"):
        with section("upgrade", needed=True):
            set_app("VMISS")
            open_main()
            tap("网站分流")
            tap("添加网站")
            write("example.com")
            tap("选择出口")
            tap("Taxi-JP-Reality")
            tap(OK)
            time.sleep(1.5)
            back()
            # Another app than the one whose connections are looked at.
            other = network_app()
            open_main()
            tap("应用分流")
            tap("查找")
            write(other)
            press(other)
            tap("绕过 VPN")
            tap(OK)
            time.sleep(1.5)
            shell("input keyevent 3")
            time.sleep(4)
            wait_vpn(True)
            expect("before: the app", "VMISS", ("tcp",), "www.example.org")
            expect("before: the site", "Taxi-JP-Reality", ("tcp",))

            def kept():
                return {
                    "routing": shell(f"cat {DATA}/files/routing/*.json"),
                    "profile": shell(f"cat {DATA}/files/imported/*/config.yaml"),
                    "access control": sorted(re.findall(re.escape(other) + "|DenySelected", shell(f"cat {DATA}/shared_prefs/service.xml"))),
                }

            large()
            time.sleep(17)  # it writes the usage down every 15 seconds
            counted = usage()
            before = kept()
            check("before: all of it is there", all(before.values()) and len(before["access control"]) == 2, before)
            # Android takes it only with the signature of the old one.
            print(adb("install", "-r", APK, timeout=240).decode())
            wait_vpn(False)
            for what, value in kept().items():
                check(f"kept: {what}", value == before[what], value)
            open_main()
            shown = texts()
            shot("upgraded")
            check("the profile is still the chosen one", any("e2e" in t for t in shown), shown)
            if not running():
                tap("点此启动")
            check("the VPN starts", wait_vpn(True), texts())
            expect("after: the app", "VMISS", ("tcp",), "www.example.org")
            expect("after: the site", "Taxi-JP-Reality", ("tcp",))
            if tailnet:
                use_home()
                check("after: no new login to tailscale", login_asked(15) is None, login_asked())
                check("after: the same machine there", tailnet.nodes() == nodes, (nodes, tailnet.nodes()))
                check("after: it is connected", tailnet.connected(), "no")
            told = notification()
            check("the notification has the nodes", told["title"].startswith("e2e · ") and "VMISS" in told["actions"], told)
            go("流量统计")
            time.sleep(3)
            check("the traffic from before is still counted", all(usage().get(k, (0, 0))[1] >= v[1] for k, v in counted.items()) and counted, (counted, usage()))
            back()
            go("VPS 流量")
            check("the new page is there", find("地址") is not None, texts())
            back()
            go("设置")
            tap("应用")
            row = need("熄屏省电")
            switches = [n for n in phone.screen() if n.checked and abs(n.at[1] - row.at[1]) < 150]
            check("so is the new setting, and it is on", bool(switches), texts())
            open_main()
            tap("应用分流")
            tap("查找")
            write(other)
            time.sleep(1.5)
            check("the app outside the VPN still is", any("绕过 VPN" in t for t in texts()), texts())

    if PART in ("", "tools"):
        with section("delay test"):
            set_app("VMISS")
            go("代理")
            tap("延迟测试")
            time.sleep(8)
            shot("delay")
            back()

    if PART in ("", "tools"):
        with section("log"):
            go("日志")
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

    # Other processes crash too, such as the one that reads the screen.
    crashes = re.findall(r"Process: (%s\S*)" % re.escape(PKG), adb("logcat", "-d", "-b", "crash").decode(errors="replace"))
    native = "Fatal signal" in "".join(l for l in adb("logcat", "-d").decode(errors="replace").splitlines() if ".tsubasa" in l)
    check("the app did not crash", not crashes and not native, crashes)


def fill_passwords(text, count):
    time.sleep(1)
    fields = lambda: [n for n in phone.screen() if n.cls == "android.widget.EditText"]
    check(f"asks for a password {count} times", len(fields()) == count, len(fields()))
    for i in range(count):
        # Looked up each time: the keyboard moves the dialog.
        shell("input tap %d %d" % fields()[i].at)
        time.sleep(1)
        write(text)


def show_root(name):
    """Goes to a place in Android's file picker."""
    tap(re.compile("根目录|Show roots"))
    tap(re.compile(name))
    time.sleep(1.5)


def storage():
    """What the picker calls the phone's own storage."""
    names = [shell("settings get global device_name").strip(), shell("getprop ro.product.model").strip()]
    return "^(%s)$" % "|".join(re.escape(n) for n in names if n and n != "null")


def pick_file(what, root=None):
    if find(what, 4) is None:
        shot("picker")
        if root:
            show_root(root)
        else:
            show_root(storage())
            tap("Documents")
            tap("Clash")
    tap(what)


def choose_folder():
    time.sleep(2)
    shot("folder-picker")
    if find("Clash", 2) is None and find("Documents", 2) is None:
        show_root(storage())
    if find("Clash", 2) is None:
        tap("Documents")
    tap("Clash")
    time.sleep(1)
    shot("folder")
    tap(re.compile("(?i)^(使用此文件夹|use this folder)$"))
    tap(re.compile("(?i)^(允许|allow)$"))
    time.sleep(1.5)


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
