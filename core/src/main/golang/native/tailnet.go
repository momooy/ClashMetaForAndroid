package main

//#include "bridge.h"
import "C"

import (
	"unsafe"

	"cfa/native/tailnet"
)

// subscribeLogins passes the nodes that wait for a login, now and at each change,
// to an interface like the log's.
//
//export subscribeLogins
func subscribeLogins(remote unsafe.Pointer) {
	go tailnet.Watch(func(logins []tailnet.Login) bool {
		if C.logcat_received(remote, marshalJson(logins)) != 0 {
			C.release_object(remote)
			return false
		}
		return true
	})
}
