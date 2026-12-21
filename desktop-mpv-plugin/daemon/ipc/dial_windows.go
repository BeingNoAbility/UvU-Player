//go:build windows

package ipc

import (
	"context"
	"io"
	"os"
	"time"
)

func dialSocket(ctx context.Context, addr string) (io.ReadWriteCloser, error) {
	deadline := time.Now().Add(4 * time.Second)
	for {
		f, err := os.OpenFile(addr, os.O_RDWR, 0)
		if err == nil {
			return f, nil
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
		case <-time.After(80 * time.Millisecond):
		}
	}
}
