//go:build !android

package app

// NotifyDnsChanged does nothing here: the core has a place for the system's
// resolvers on Android only. With it the packages that use this one can be
// tested where they are built.
func NotifyDnsChanged(string) {}
