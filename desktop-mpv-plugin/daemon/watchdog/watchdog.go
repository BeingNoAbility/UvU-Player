package watchdog

import (
	"context"
	"time"
)

// Monitor terminates the daemon context cleanly if either IPC disconnects (EOF)
// or the parent mpv PID dies (zero-zombie protection even under SIGKILL).
func Monitor(ctx context.Context, cancel context.CancelFunc, ipcDone <-chan struct{}, parentPID int, pollInterval time.Duration) {
	if pollInterval <= 0 {
		pollInterval = 250 * time.Millisecond
	}
	ticker := time.NewTicker(pollInterval)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			return
		case <-ipcDone:
			cancel()
			return
		case <-ticker.C:
			if parentPID > 0 && !IsParentAlive(parentPID) {
				cancel()
				return
			}
		}
	}
}
