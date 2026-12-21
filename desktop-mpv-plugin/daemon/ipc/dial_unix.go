//go:build !windows

package ipc

import (
	"context"
	"io"
	"net"
	"time"
)

func dialSocket(ctx context.Context, addr string) (io.ReadWriteCloser, error) {
	var d net.Dialer
	deadline := time.Now().Add(4 * time.Second)
	for {
		c, err := d.DialContext(ctx, "unix", addr)
		if err == nil {
			return c, nil
		}
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		if time.Now().After(deadline) {
			return nil, err
		}
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-time.After(60 * time.Millisecond):
		}
	}
}
