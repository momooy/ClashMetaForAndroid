package tunnel

// Suspend says that the phone's screen is off, or on again. The recorder then
// looks at the open connections less often. The nodes that have something of
// their own to do by the clock are told beside this (suspend in native).
//
// WARNING: don't call core's Tunnel.OnSuspend/OnRunning at here,
// this will cause the core to stop processing new incoming connections when the screen is locked.
func Suspend(s bool) {
	recorded.rest(s)
}
