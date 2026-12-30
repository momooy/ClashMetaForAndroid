"""Stand-ins for the nodes: SOCKS5 servers that answer in their own name, so that
a connection shows which exit it took. Port 443 is passed on for real, as the
delay test needs a site to answer. Also serves the test subscription."""
import http.server
import json
import os
import select
import socket
import socketserver
import struct
import subprocess
import threading
import time
import urllib.request


# What stands behind these ports: a site that hangs up without a word, and one
# that sends as much as it says.
SILENT, LARGE, LARGE_SIZE = 91, 90, 3_000_000


def read(c, n):
    data = b""
    while len(data) < n:
        part = c.recv(n - len(data))
        if not part:
            raise EOFError
        data += part
    return data


def read_address(take):
    kind = take(1)[0]
    if kind == 1:
        host = socket.inet_ntoa(take(4))
    elif kind == 3:
        host = take(take(1)[0]).decode()
    else:
        host = socket.inet_ntop(socket.AF_INET6, take(16))
    return host, struct.unpack("!H", take(2))[0]


class Exit(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, name, port):
        self.name, self.seen = name, []
        super().__init__(("0.0.0.0", port), Handler)
        threading.Thread(target=self.serve_forever, daemon=True).start()


class Handler(socketserver.BaseRequestHandler):
    def handle(self):
        try:
            self.talk()
        except (EOFError, OSError):
            pass

    def talk(self):
        c = self.request
        c.settimeout(60)
        read(c, read(c, 2)[1])
        c.sendall(b"\5\0")
        command = read(c, 3)[1]
        host, port = read_address(lambda n: read(c, n))
        if command == 3:
            return self.udp(c)
        self.server.seen.append(("tcp", host, port))
        if port == 443:
            return self.forward(c, host, port)
        c.sendall(b"\5\0\0\1\0\0\0\0\0\0")
        c.recv(4096)
        if port == SILENT:
            return
        if port == LARGE:
            c.sendall(bytes(LARGE_SIZE))
        c.sendall(b"HTTP/1.0 200 OK\r\n\r\nEXIT=%s\n" % self.server.name.encode())

    def udp(self, c):
        u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        u.bind(("0.0.0.0", 0))
        c.sendall(b"\5\0\0\1\0\0\0\0" + struct.pack("!H", u.getsockname()[1]))

        def answer():
            while True:
                try:
                    data, peer = u.recvfrom(4096)
                except OSError:
                    return
                at = [3]

                def take(n):
                    at[0] += n
                    return data[at[0] - n:at[0]]

                self.server.seen.append(("udp", *read_address(take)))
                u.sendto(data[:at[0]] + b"EXIT=%s\n" % self.server.name.encode(), peer)

        threading.Thread(target=answer, daemon=True).start()
        c.settimeout(None)
        while c.recv(4096):
            pass
        u.close()

    def forward(self, c, host, port):
        far = socket.create_connection((host, port), 10)
        c.sendall(b"\5\0\0\1\0\0\0\0\0\0")

        def copy(a, b):
            try:
                while data := a.recv(16384):
                    b.sendall(data)
            except OSError:
                pass
            for s in (a, b):
                try:
                    s.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass

        threading.Thread(target=copy, args=(far, c), daemon=True).start()
        copy(c, far)


class TsubasaExit:
    """An exit that speaks the tsubasa protocol (tsubasa-exit), a process of its own."""

    binary = "./tsubasa-exit-bin"

    def __init__(self, name, port, password, look=""):
        self.port, self.seen, self.process = port, [], None
        self.command = [self.binary, "-name", name, "-listen", f"0.0.0.0:{port}", "-password", password, "-look", look]

    def start(self):
        self.process = subprocess.Popen(self.command, stdout=subprocess.PIPE, text=True)
        assert self.process.stdout.readline().startswith("listening")
        threading.Thread(target=self.read, args=(self.process.stdout,), daemon=True).start()

    def read(self, out):
        for line in out:
            self.seen.append(line.strip())

    def stop(self):
        self.process.kill()
        self.process.wait()


class Tailnet:
    """tailscale's own server for tests (tailnet-control), a process of its own."""

    def __init__(self, port):
        self.at, self.base = f"http://127.0.0.1:{port}", f"http://10.0.2.2:{port}"
        self.process = subprocess.Popen(["./tailnet-control-bin", "-listen", f"0.0.0.0:{port}", "-base", self.base], stdout=subprocess.PIPE, text=True)
        assert self.process.stdout.readline().startswith("listening")
        self.logins = 0
        threading.Thread(target=self.read, daemon=True).start()

    def read(self):
        for line in self.process.stdout:
            print("tailnet:", line.strip(), flush=True)
            self.logins += line.startswith("login true")

    def get(self, path):
        with urllib.request.urlopen(self.at + path, timeout=10) as r:
            return r.read().decode()

    def login(self, link):
        """Opens the link, as the user would in a browser."""
        assert link.startswith(self.base), link
        return self.get(link[len(self.base):])

    def nodes(self):
        """How many machines it has let in."""
        return int(self.get("/test/nodes").split()[0])

    def connected(self):
        return int(self.get("/test/nodes").split()[2]) > 0

    def expire(self):
        self.get("/test/expire")


class Subscription:
    def __init__(self, port):
        self.text, self.hits = "", 0
        outer = self

        class H(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                outer.hits += 1
                self.send_response(200)
                self.end_headers()
                self.wfile.write(outer.text.encode())

            def log_message(self, *_):
                pass

        server = http.server.ThreadingHTTPServer(("0.0.0.0", port), H)
        threading.Thread(target=server.serve_forever, daemon=True).start()


class Wire:
    """The way to an exit, which counts what goes over it. It can also forget the
    phone, as the router of a home does with one that was silent for long: what
    comes from the phone then reaches the exit from another port, and the answers
    to the old one are lost."""

    def __init__(self, port, to):
        self.count, self.bytes, self.to = 0, 0, ("127.0.0.1", to)
        self.bursts, self.last = 0, 0.0  # with a second of nothing between two: how often a radio is woken
        self.near = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.near.bind(("0.0.0.0", port))
        self.far = {}  # by the address the phone sends from
        threading.Thread(target=self.run, daemon=True).start()

    def forget(self):
        self.far, old = {}, self.far
        time.sleep(0.3)
        for s in old.values():
            s.close()

    def run(self):
        while True:
            far = dict(self.far)
            ready, _, _ = select.select([self.near, *far.values()], [], [], 0.2)
            for s in ready:
                try:
                    data, peer = s.recvfrom(65535)
                except OSError:
                    continue
                self.count += 1
                self.bytes += len(data)
                if time.monotonic() - self.last > 1:
                    self.bursts += 1
                self.last = time.monotonic()
                if s is not self.near:
                    self.near.sendto(data, next(p for p, f in far.items() if f is s))
                    continue
                if peer not in self.far:
                    self.far[peer] = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                self.far[peer].sendto(data, self.to)


class Sniffer:
    """What somebody on the way sees of what the phone sends to these ports (sniff.py)."""

    def __init__(self, *ports):
        self.seen = {str(p): {"n": 0, "records": 0, "longest": 0, "first": 0} for p in ports}
        self.process = subprocess.Popen(["sudo", "python3", os.path.join(os.path.dirname(os.path.abspath(__file__)), "sniff.py"), *map(str, ports)],
                                        stdout=subprocess.PIPE, text=True)
        assert self.process.stdout.readline().startswith("looking")
        threading.Thread(target=self.read, daemon=True).start()

    def read(self):
        for line in self.process.stdout:
            self.seen = json.loads(line)

    def of(self, port):
        time.sleep(2.5)  # it says so once a second
        return self.seen[str(port)]


class Komari:
    """Answers as Komari 1.7.0 does on a private site (web/router, web/rpc/jsonrpc)."""

    GB = 1 << 30

    def __init__(self, port, key):
        self.key, self.version, self.scopes, self.asked = key, "1.7.0", {"nodes:read"}, []
        self.nodes = {  # name: limit in GB, how it counts, up and down in GB, online
            "vmiss-la": [1000, "sum", 300, 550, True],
            "taxi-tokyo": [500, "max", 60, 100, True],
            "bench-box": [0, "", 1, 2, False],
        }
        outer = self

        class H(http.server.BaseHTTPRequestHandler):
            def answer(self, code, value):
                body = json.dumps(value).encode()
                self.send_response(code)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def handle_any(self):
                body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
                outer.asked.append(f"{self.command} {self.path}")
                if self.headers.get("Authorization") != f"Bearer {outer.key}":
                    return self.answer(401, {"status": "error", "message": "Private site is enabled, please login first."})
                if self.path == "/api/nodes":
                    return self.answer(200, {"status": "success", "message": "", "data": outer.list()})
                if self.path == "/api/rpc2":
                    return self.answer(200, [outer.rpc(c) for c in json.loads(body)])
                self.answer(404, {})

            do_GET = do_POST = handle_any

            def log_message(self, *_):
                pass

        server = http.server.ThreadingHTTPServer(("0.0.0.0", port), H)
        threading.Thread(target=server.serve_forever, daemon=True).start()

    def list(self):
        return [{"uuid": f"id-{name}", "name": name, "weight": i, "hidden": False, "ipv4": "192.0.2.77",
                 "traffic_limit": limit * self.GB, "traffic_limit_type": kind}
                for i, (name, (limit, kind, *_)) in enumerate(self.nodes.items())]

    def status(self):
        return {f"id-{name}": {
            "client": f"id-{name}", "time": "2026-12-28T10:00:00.123456789+08:00", "online": online,
            "net_total_up": up * self.GB, "net_total_down": down * self.GB, "traffic_cycle_mode": "monthly",
            "traffic_cycle_start": "2026-12-01T00:00:00+08:00", "traffic_cycle_end": "2027-01-01T00:00:00+08:00",
        } for name, (_, _, up, down, online) in self.nodes.items()}

    def rpc(self, call):
        def ok(value):
            return {"jsonrpc": "2.0", "id": call["id"], "result": value}

        def scoped(scope):
            if scope in self.scopes:
                return ok({})
            return {"jsonrpc": "2.0", "id": call["id"], "error": {"code": -32041, "message": "permission denied"}}

        return {
            "common:getMe": lambda: ok({"logged_in": True, "username": "phone"}),
            "common:getVersion": lambda: ok({"version": self.version, "hash": "e2e"}),
            "common:getNodesLatestStatus": lambda: ok(self.status()),
            "admin:getLastRunVersion": lambda: scoped("system:read"),
            "admin:terminalList": lambda: scoped("terminal:access"),
        }[call["method"]]()
