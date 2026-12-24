"""Stand-ins for the nodes: SOCKS5 servers that answer in their own name, so that
a connection shows which exit it took. Port 443 is passed on for real, as the
delay test needs a site to answer. Also serves the test subscription."""
import http.server
import socket
import socketserver
import struct
import subprocess
import threading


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

    def __init__(self, name, port, password, look=""):
        self.port, self.seen, self.process = port, [], None
        self.command = ["./tsubasa-exit-bin", "-name", name, "-listen", f"0.0.0.0:{port}", "-password", password, "-look", look]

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
