// Command lib exports the tsbridge Go API as a C archive for iOS.
package main

/*
#include <stdlib.h>
*/
import "C"

import (
	"sync"
	"unsafe"

	"github.com/EstebanForge/pi-roam-clients/ios/tsnet"
)

var (
	lastErrMu sync.Mutex
	lastErr   string
)

func setLastErr(err error) {
	lastErrMu.Lock()
	defer lastErrMu.Unlock()
	if err == nil {
		lastErr = ""
	} else {
		lastErr = err.Error()
	}
}

//export PiRoamStart
func PiRoamStart(stateDir, hostname, upstream *C.char, port C.int) *C.char {
	proxy, err := tsbridge.Start(C.GoString(stateDir), C.GoString(hostname), C.GoString(upstream), int(port))
	setLastErr(err)
	if err != nil {
		return C.CString("")
	}
	return C.CString(proxy)
}

//export PiRoamLastError
func PiRoamLastError() *C.char {
	lastErrMu.Lock()
	defer lastErrMu.Unlock()
	return C.CString(lastErr)
}

//export PiRoamState
func PiRoamState() *C.char {
	return C.CString(tsbridge.State())
}

//export PiRoamLoginURL
func PiRoamLoginURL() *C.char {
	return C.CString(tsbridge.LoginURL())
}

//export PiRoamProxyURL
func PiRoamProxyURL() *C.char {
	return C.CString(tsbridge.ProxyURL())
}

//export PiRoamStop
func PiRoamStop() {
	tsbridge.Stop()
}

//export PiRoamSignOut
func PiRoamSignOut(stateDir *C.char) {
	tsbridge.SignOut(C.GoString(stateDir))
}

//export PiRoamFree
func PiRoamFree(p *C.char) {
	C.free(unsafe.Pointer(p))
}

func main() {}
