package ipc

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"sync"
	"sync/atomic"
	"time"
)

type Event struct {
	Event string          `json:"event"`
	ID    int64           `json:"id,omitempty"`
	Name  string          `json:"name,omitempty"`
	Data  json.RawMessage `json:"data,omitempty"`
}

type Response struct {
	RequestID int64           `json:"request_id,omitempty"`
	Error     string          `json:"error,omitempty"`
	Data      json.RawMessage `json:"data,omitempty"`
}

type Client struct {
	conn   io.ReadWriteCloser
	wmu    sync.Mutex
	pmu    sync.Mutex
	nextID atomic.Int64
	pend   map[int64]chan Response
	events chan Event
	done   chan struct{}
	once   sync.Once
}

func Connect(ctx context.Context, socketPath string) (*Client, error) {
	conn, err := dialSocket(ctx, socketPath)
	if err != nil {
		return nil, err
	}
	c := &Client{
		conn:   conn,
		pend:   make(map[int64]chan Response),
		events: make(chan Event, 128),
		done:   make(chan struct{}),
	}
	go c.readLoop()
	return c, nil
}

func (c *Client) Done() <-chan struct{} {
	return c.done
}

func (c *Client) Events() <-chan Event {
	return c.events
}

func (c *Client) Close() {
	c.once.Do(func() {
		_ = c.conn.Close()
		close(c.done)
		c.pmu.Lock()
		for id, ch := range c.pend {
			close(ch)
			delete(c.pend, id)
		}
		c.pmu.Unlock()
	})
}

func (c *Client) readLoop() {
	defer c.Close()
	sc := bufio.NewScanner(c.conn)
	buf := make([]byte, 64*1024)
	sc.Buffer(buf, 8*1024*1024)
	for sc.Scan() {
		line := sc.Bytes()
		if len(line) == 0 {
			continue
		}
		var probe struct {
			RequestID int64  `json:"request_id"`
			Event     string `json:"event"`
		}
		if err := json.Unmarshal(line, &probe); err != nil {
			continue
		}
		if probe.Event != "" {
			var ev Event
			if json.Unmarshal(line, &ev) == nil {
				c.enqueueEvent(ev)
			}
			continue
		}
		if probe.RequestID != 0 {
			var resp Response
			if json.Unmarshal(line, &resp) == nil {
				c.pmu.Lock()
				ch, ok := c.pend[resp.RequestID]
				if ok {
					delete(c.pend, resp.RequestID)
				}
				c.pmu.Unlock()
				if ok {
					ch <- resp
					close(ch)
				}
			}
		}
	}
}

func isDroppableEvent(ev Event) bool {
	return ev.Event == "property-change" && ev.Name == "time-pos"
}

// enqueueEvent never blocks the IPC reader loop. When the buffer is full,
// high-frequency time-pos property-change events are shed first so critical
// lifecycle/input events (e.g. file-loaded, user-data/uvu-cmd) are never lost.
func (c *Client) enqueueEvent(ev Event) {
	select {
	case c.events <- ev:
		return
	default:
	}
	if isDroppableEvent(ev) {
		return
	}
	capN := cap(c.events)
	kept := make([]Event, 0, capN)
	droppedAnyTimePos := false
	for {
		select {
		case queued := <-c.events:
			if isDroppableEvent(queued) {
				droppedAnyTimePos = true
				continue
			}
			kept = append(kept, queued)
		default:
			goto drained
		}
	}
drained:
	if !droppedAnyTimePos && len(kept) >= capN {
		kept = kept[1:]
	}
	for _, item := range kept {
		select {
		case c.events <- item:
		default:
		}
	}
	select {
	case c.events <- ev:
	default:
	}
}

func (c *Client) Command(ctx context.Context, cmd any) (Response, error) {
	id := c.nextID.Add(1)
	payload, err := json.Marshal(map[string]any{
		"command":    cmd,
		"request_id": id,
	})
	if err != nil {
		return Response{}, err
	}
	payload = append(payload, '\n')

	ch := make(chan Response, 1)
	c.pmu.Lock()
	select {
	case <-c.done:
		c.pmu.Unlock()
		return Response{}, errors.New("ipc client closed")
	default:
		c.pend[id] = ch
	}
	c.pmu.Unlock()

	c.wmu.Lock()
	_, werr := c.conn.Write(payload)
	c.wmu.Unlock()
	if werr != nil {
		c.pmu.Lock()
		delete(c.pend, id)
		c.pmu.Unlock()
		c.Close()
		return Response{}, werr
	}

	timer := time.NewTimer(5 * time.Second)
	defer timer.Stop()

	select {
	case resp, ok := <-ch:
		if !ok {
			return Response{}, errors.New("ipc connection closed")
		}
		if resp.Error != "" && resp.Error != "success" {
			return resp, fmt.Errorf("mpv command error: %s", resp.Error)
		}
		return resp, nil
	case <-ctx.Done():
		c.pmu.Lock()
		delete(c.pend, id)
		c.pmu.Unlock()
		return Response{}, ctx.Err()
	case <-c.done:
		return Response{}, errors.New("ipc connection closed")
	case <-timer.C:
		c.pmu.Lock()
		delete(c.pend, id)
		c.pmu.Unlock()
		return Response{}, errors.New("mpv command timeout")
	}
}

func (c *Client) ObserveProperty(ctx context.Context, id int64, name string) error {
	_, err := c.Command(ctx, []any{"observe_property", id, name})
	return err
}

func (c *Client) SetProperty(ctx context.Context, name string, val any) error {
	_, err := c.Command(ctx, []any{"set_property", name, val})
	return err
}

func (c *Client) GetPropertyRaw(ctx context.Context, name string) (json.RawMessage, error) {
	resp, err := c.Command(ctx, []any{"get_property", name})
	if err != nil {
		return nil, err
	}
	return resp.Data, nil
}

func (c *Client) ShowOSDOverlay(ctx context.Context, id int, data string, resX, resY int) error {
	_, err := c.Command(ctx, map[string]any{
		"name":   "osd-overlay",
		"id":     id,
		"format": "ass-events",
		"data":   data,
		"res_x":  resX,
		"res_y":  resY,
	})
	return err
}

func (c *Client) RemoveOSDOverlay(ctx context.Context, id int) error {
	_, err := c.Command(ctx, map[string]any{
		"name":   "osd-overlay",
		"id":     id,
		"format": "none",
		"data":   "",
	})
	return err
}
