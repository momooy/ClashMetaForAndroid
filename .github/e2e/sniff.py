"""Looks at the UDP datagrams that go to the given ports on this host, and says each
second what it has seen, as JSON by port: how many there were, how many begin as a
TLS record does (17 03 03), how long the longest was, and how many had the first byte
that most have. Needs root: sudo python3 sniff.py PORT..."""
import json
import socket
import struct
import sys
import time
from collections import Counter

ports = {int(p): {"n": 0, "records": 0, "longest": 0, "first": Counter()} for p in sys.argv[1:]}
wire = socket.socket(socket.AF_PACKET, socket.SOCK_DGRAM, socket.htons(0x0800))
wire.bind(("lo", 0x0800))
wire.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 8 << 20)
wire.settimeout(0.2)
print("looking", flush=True)
told = time.monotonic()
while True:
    try:
        packet, (_, _, kind, *_) = wire.recvfrom(65535)
    except socket.timeout:
        packet, kind = b"", 0
    head = (packet[0] & 15) * 4 if packet else 0
    # What leaves by the loopback comes in by it as well: once is enough.
    if kind != socket.PACKET_OUTGOING and head and packet[9] == socket.IPPROTO_UDP:
        _, to, length = struct.unpack_from("!HHH", packet, head)
        data = packet[head + 8:head + length]
        if to in ports and data:
            seen = ports[to]
            seen["n"] += 1
            seen["records"] += data.startswith(b"\x17\x03\x03")
            seen["longest"] = max(seen["longest"], len(data))
            seen["first"][data[0]] += 1
    if time.monotonic() - told > 1:
        told = time.monotonic()
        print(json.dumps({p: {**s, "first": max(s["first"].values(), default=0)} for p, s in ports.items()}), flush=True)
