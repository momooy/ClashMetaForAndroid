package app

import (
	"net"
	"sync/atomic"
	"syscall"

	"cfa/native/platform"
)

// tunContext is replaced when the VPN starts and stops, while sockets are
// opened.
type tunContext struct {
	markSocket     func(fd int) bool
	querySocketUid func(protocol int, source, target string) int
}

var tun atomic.Pointer[tunContext]

// MarkSocket keeps a socket outside the VPN. False says that the VPN did not
// take it: what goes through that socket would come back in by the VPN. With no
// VPN running there is nothing to keep it out of, and it is true.
func MarkSocket(fd int) bool {
	return tun.Load().markSocket(fd)
}

func QuerySocketUid(source, target net.Addr) int {
	var protocol int

	switch source.Network() {
	case "udp", "udp4", "udp6":
		protocol = syscall.IPPROTO_UDP
	case "tcp", "tcp4", "tcp6":
		protocol = syscall.IPPROTO_TCP
	default:
		return -1
	}

	if PlatformVersion() < 29 {
		return platform.QuerySocketUidFromProcFs(source, target)
	}

	return tun.Load().querySocketUid(protocol, source.String(), target.String())
}

func ApplyTunContext(markSocket func(fd int) bool, querySocketUid func(int, string, string) int) {
	if markSocket == nil {
		markSocket = func(int) bool { return true }
	}

	if querySocketUid == nil {
		querySocketUid = func(int, string, string) int { return -1 }
	}

	tun.Store(&tunContext{markSocket, querySocketUid})
}

func init() {
	ApplyTunContext(nil, nil)
}
