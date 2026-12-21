package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/app"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/ipc"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/watchdog"
)

func main() {
	socketPath := flag.String("socket", "", "mpv --input-ipc-server socket/pipe path")
	parentPID := flag.Int("parent-pid", 0, "mpv process PID for anti-zombie watchdog")
	configPath := flag.String("config", "", "optional JSON config path")
	cacheDir := flag.String("cache-dir", "", "optional local cache directory")
	debugState := flag.Bool("debug-state", false, "push periodic debug state snapshots to user-data/uvu-osd-debug")
	dumpCanonical := flag.Bool("dump-canonical-settings", false, "print canonical settings JSON and exit")
	flag.Parse()

	if *dumpCanonical {
		proj := config.DefaultConfig().CanonicalProjection()
		raw, err := json.MarshalIndent(proj, "", "  ")
		if err != nil {
			fmt.Fprintf(os.Stderr, "uvu-mpv-daemon: marshal canonical settings failed: %v\n", err)
			os.Exit(1)
		}
		fmt.Println(string(raw))
		return
	}

	if *socketPath == "" {
		fmt.Fprintln(os.Stderr, "uvu-mpv-daemon: --socket is required")
		os.Exit(2)
	}

	cfg := config.Load(*configPath)
	if *cacheDir != "" {
		cfg.CacheDir = *cacheDir
	}
	cfg.DebugState = *debugState

	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()

	client, err := ipc.Connect(ctx, *socketPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "uvu-mpv-daemon: failed to connect IPC %s: %v\n", *socketPath, err)
		os.Exit(1)
	}
	defer client.Close()

	go watchdog.Monitor(ctx, cancel, client.Done(), *parentPID, 250*time.Millisecond)

	engine := app.NewEngine(cfg, client)
	if err := engine.Run(ctx); err != nil {
		fmt.Fprintf(os.Stderr, "uvu-mpv-daemon: %v\n", err)
		os.Exit(1)
	}
}
