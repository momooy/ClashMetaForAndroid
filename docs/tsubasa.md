# tsubasa in this build

This build runs [yamabiko](https://github.com/momooy/yamabiko)'s proxy mode
inside the core, so a profile can send what its rules choose over the tsubasa
protocol to a `tsubasa-tun -streams` exit.

## The server

On a Linux VPS, as root:

    curl -fsSL https://raw.githubusercontent.com/momooy/tsubasa/feature/android-quickstart/deploy/install-server.sh | sudo bash

It prints the profile for the phone and keeps it in
`/etc/tsubasa/phone-profile.yaml`.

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
    prefix = "tls"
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

The block adds a `socks5` proxy named `tsubasa` (pointing at the local proxy)
unless the profile has a proxy of that name already; groups and rules use it
like any other. TCP goes as streams when the exit runs with `-streams`, UDP
through the tunnel as packets. yamabiko's sockets to the exit go through
`VpnService.protect`, and are opened again when the VPN starts.

The log page shows yamabiko's messages with `[TSUBASA]` in front. Look for
`the exit takes streams`.

## Limits

- `faketcp` transports need root and do not work here; `udp`, `tcp` and `auto` do.
- One exit (`server`, or `exits` in `config`); yamabiko's `nodes` are not taken
  in proxy mode yet.
- yamabiko and tsubasa are under the PolyForm Noncommercial License: a build
  with them is for noncommercial use only, and is not to be published.
