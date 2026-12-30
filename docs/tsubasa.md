# tsubasa in this build

This build runs [yamabiko](https://github.com/momooy/yamabiko)'s proxy mode
inside the core, so a profile can send what its rules choose over the tsubasa
protocol to a `tsubasa-tun -streams` exit. It has tsubasa 313.90 in it, which
works with any exit of 310, 312 or 313; what 313 has over 310 in speed needs
both ends.

## The server

On a Linux VPS, as root:

    curl -fsSL https://raw.githubusercontent.com/momooy/tsubasa/feature/android-313/deploy/install-server.sh | sudo bash

It installs 313.90, prints the profile for the phone and keeps it in
`/etc/tsubasa/phone-profile.yaml`. Run again on a server that has an older one,
it puts the new one in its place and keeps the password and the port.

## The profile

A top-level `tsubasa` block turns it on:

```yaml
tsubasa:
  server: "203.0.113.7:15300"   # the exit
  password: "the tunnel's password"
  # name: tsubasa               # the proxy the block adds (default tsubasa)
  # listen: 127.0.0.1:7899      # where the local proxy listens (loopback only)
  config: |                     # more yamabiko settings, as TOML; must match the exit
    [obfs]
    enabled = true
    [fec]
    enabled = true

proxy-groups:
  - name: PROXY
    type: select
    proxies: [tsubasa, DIRECT]

rules:
  - GEOIP,LAN,DIRECT,no-resolve
  - MATCH,PROXY
```

A profile from before 313 may have `prefix = "tls"` under `[obfs]`. It still
works, but each packet then begins as a TLS record does, by which one rule
finds them all: take the line out. The app does not do it by itself. Servers of
310 and of 313 both do without. Each end goes by its own setting for what it
sends: a server with `-obfs-prefix tls` is to lose that too, before the phone or
after it.

### Several nodes

`tsubasa-nodes` is a list of such blocks, for nodes to choose between in one
profile. Each needs a `name` and a `listen` port of its own; the other fields
are those above:

```yaml
tsubasa-nodes:
  - name: jp
    server: "203.0.113.7:15300"
    password: "the tunnel's password"
    listen: 127.0.0.1:7899
    config: |
      [obfs]
      enabled = true
  - name: jp-quic
    server: "203.0.113.7:443"
    password: "the other tunnel's password"
    listen: 127.0.0.1:7900
    config: |
      tun-addr = "10.43.0.2/24"
      look = "quic"
      look-name = "example.com"

proxy-groups:
  - name: PROXY
    type: select
    proxies: [jp, jp-quic, DIRECT]
```

Under `look = "quic"` the phone sends no datagram longer than 1250 bytes, as a
browser does (since 313.70, whatever the server has). `look-name` takes several
names with commas between them, and can be left out: a name that a network cuts
off is left for another. A name of your own that leads to the server, with a
site behind it, is the one that fits its address.

A profile has `tsubasa` or `tsubasa-nodes`, not both. The list is checked
whole when the subscription is fetched and when it is loaded: a name or a port
that is there twice, a name another proxy or group has, a port that is not on
the loopback, a field that is unknown or missing, or settings yamabiko does not
take refuse the profile, and what runs goes on. The message says which node
and which field, and has no password in it. A build from before this one does
not know the list; give it a subscription with the single block.

Each node runs by itself. An update starts again only the nodes that changed,
and an exit that does not answer, or a port that is taken, is that node's
alone. A node that fails is not replaced by another or by DIRECT.

### Tunnels come and go with their use

This is so for `tsubasa` and for each of `tsubasa-nodes`. A node's local port
listens from the start, and its tunnel is made by the first connection sent to
the node (one handshake, a round trip or two to the exit) and closed a minute
after the last one has ended. A node that is not chosen costs nothing. A
tunnel that is up opens a socket every second, to notice a change of network,
and sends a question every 15 seconds or so (`keepalive`), also with nothing to
carry, while the screen is on. Else it waits to be woken by what there is to do.

- Several nodes in use at once each have their tunnel.
- The delay test uses every node it tests, and so has each tunnel up for a
  minute. So does a `url-test` or `fallback` group on each of its checks: with
  an `interval` near a minute its nodes are always up. Put tsubasa nodes in a
  `select` group.
- A connection to an exit that does not answer fails after up to ten seconds.
- `control` or `metrics` in `config` keeps that node's tunnel up all the time.

### With the screen off

With the screen off, and "Save power with the screen off" on (Settings, App), a
tunnel that has nothing to carry does those two in one go about every 50
seconds, and nothing else. That is often enough for the port that a home router
or a mobile network keeps open for UDP in most cases, and the exit notices
nothing. What is sent or arrives in between is carried as always.

When the screen comes on, and on each change of the phone's networks, the
exit is asked at once whether it still knows the tunnel. Without an answer the
tunnel is made anew, in a round trip or two, and does not wait for the failure
to be noticed. The exit needs no change for this. One of 313.05 or later keeps
the tunnel of a phone that slept for longer than two minutes, and what was open
in it, for up to a day; one of 310 lets it go, and what was open is opened again.

A phone in deep sleep stops the clocks of all apps, so the pause can be longer
than 55 seconds. What of that is good for the battery, and whether a message
comes later, can be seen only on the phone.

## How it works

A block adds a `socks5` proxy of its name, pointing at the local proxy; groups
and rules use it like any other. (The single block adds none when the profile
has a proxy of that name already.) TCP goes as streams when the exit runs with `-streams`, UDP
through the tunnel as packets. yamabiko's sockets to the exit go through
`VpnService.protect`, and are opened again when the VPN starts. A socket that
`protect` refuses carries nothing: its connection fails.

The log page shows yamabiko's messages with `[TSUBASA]` and the node's name in
front. `the tunnel to the exit 203.0.113.7:443 is up` says which exit a node
reached; look for `the exit takes streams` too.

## Limits

- `faketcp` transports need root and do not work here. The tunnel in one TCP
  connection is gone since 312: `tcp` and `auto` are taken for `udp`.
- Two phones on one server: start it with `-multi`, and give each node a
  `tun-addr` of its own in `config` (the default is `10.9.0.2/24` for all).
  Without both, pages open on either and UDP works on one.
- One exit a node (`server`, or `exits` in `config`); yamabiko's `nodes` are not taken
  in proxy mode yet.
- Give the exit as an address. A name is looked up by the system, which asks
  the VPN's own resolver while the VPN is on.
- yamabiko and tsubasa are under the PolyForm Noncommercial License: a build
  with them is for noncommercial use only, and is not to be published.
