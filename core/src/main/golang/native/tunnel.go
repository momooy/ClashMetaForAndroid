package main

//#include "bridge.h"
import "C"

import (
	"unsafe"

	"cfa/native/app"
	"cfa/native/tsubasa"
	"cfa/native/tunnel"
)

//export queryTunnelState
func queryTunnelState() *C.char {
	mode := tunnel.QueryMode()

	response := &struct {
		Mode string `json:"mode"`
	}{mode}

	return marshalJson(response)
}

//export queryNow
func queryNow(upload, download *C.uint64_t) {
	up, down := tunnel.Now()

	*upload = C.uint64_t(up)
	*download = C.uint64_t(down)
}

//export queryTotal
func queryTotal(upload, download *C.uint64_t) {
	up, down := tunnel.Total()

	*upload = C.uint64_t(up)
	*download = C.uint64_t(down)
}

//export queryGroupNames
func queryGroupNames(excludeNotSelectable C.int) *C.char {
	return marshalJson(tunnel.QueryProxyGroupNames(excludeNotSelectable != 0))
}

//export queryGroup
func queryGroup(name C.c_string, sortMode C.c_string) *C.char {
	n := C.GoString(name)
	s := C.GoString(sortMode)

	mode := tunnel.Default

	switch s {
	case "Title":
		mode = tunnel.Title
	case "Delay":
		mode = tunnel.Delay
	}

	response := tunnel.QueryProxyGroup(n, mode, app.SubtitlePattern())

	if response == nil {
		return nil
	}

	return marshalJson(response)
}

//export queryQuick
func queryQuick(wanted C.c_string) *C.char {
	return marshalJson(tunnel.QueryQuick(C.GoString(wanted)))
}

//export healthCheck
func healthCheck(completable unsafe.Pointer, name C.c_string) {
	go func(name string) {
		tunnel.HealthCheck(name)

		C.complete(completable, nil)
	}(C.GoString(name))
}

//export testProxy
func testProxy(completable unsafe.Pointer, group, name C.c_string) {
	go func(group, name string) {
		tunnel.TestProxy(group, name)

		C.complete(completable, nil)

		C.release_object(completable)
	}(C.GoString(group), C.GoString(name))
}

//export queryConnections
func queryConnections() *C.char {
	return marshalJson(tunnel.QueryConnections())
}

//export queryClosedConnections
func queryClosedConnections() *C.char {
	return marshalJson(tunnel.QueryClosedConnections())
}

//export takeUsage
func takeUsage() *C.char {
	return marshalJson(tunnel.TakeUsage())
}

//export closeConnection
func closeConnection(id C.c_string) {
	tunnel.CloseConnection(C.GoString(id))
}

//export healthCheckAll
func healthCheckAll() {
	tunnel.HealthCheckAll()
}

//export patchSelector
func patchSelector(selector, name C.c_string) C.int {
	s := C.GoString(selector)
	n := C.GoString(name)

	if tunnel.PatchSelector(s, n) {
		return 1
	}

	return 0
}

//export queryProviders
func queryProviders() *C.char {
	return marshalJson(tunnel.QueryProviders())
}

//export updateProvider
func updateProvider(completable unsafe.Pointer, pType C.c_string, name C.c_string) {
	go func(pType, name string) {
		C.complete(completable, marshalString(tunnel.UpdateProvider(pType, name)))

		C.release_object(completable)
	}(C.GoString(pType), C.GoString(name))
}

//export suspend
func suspend(suspended C.int) {
	tunnel.Suspend(suspended != 0)
	tsubasa.SetResting(suspended != 0)

	if suspended == 0 {
		// The phone may have slept, and its timers with it: whether the exit
		// still knows the tunnel is seen now, and not by the first page asked for.
		tsubasa.Check()
	}
}

// networkChanged is told of every change of the system's networks.
//
//export networkChanged
func networkChanged() {
	tsubasa.Check()
}
