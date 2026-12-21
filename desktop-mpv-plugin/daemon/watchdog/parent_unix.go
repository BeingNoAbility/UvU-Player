//go:build !windows

package watchdog

import (
	"errors"
	"syscall"
)

func IsParentAlive(pid int) bool {
	if pid <= 1 {
		return false
	}
	err := syscall.Kill(pid, 0)
	if err == nil || errors.Is(err, syscall.EPERM) {
		return true
	}
	return false
}
