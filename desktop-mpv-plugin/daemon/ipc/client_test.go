package ipc

import (
	"encoding/json"
	"testing"
)

func TestEnqueueEventShedsTimePosBeforeCriticalEvents(t *testing.T) {
	c := &Client{
		events: make(chan Event, 4),
		done:   make(chan struct{}),
	}

	c.enqueueEvent(Event{Event: "file-loaded"})
	c.enqueueEvent(Event{Event: "property-change", Name: "time-pos", Data: json.RawMessage(`1.0`)})
	c.enqueueEvent(Event{Event: "property-change", Name: "time-pos", Data: json.RawMessage(`2.0`)})
	c.enqueueEvent(Event{Event: "property-change", Name: "sid", Data: json.RawMessage(`1`)})

	// Buffer is now full (4/4). Incoming time-pos must be dropped immediately without evicting anything.
	c.enqueueEvent(Event{Event: "property-change", Name: "time-pos", Data: json.RawMessage(`3.0`)})

	// Incoming critical user-data/uvu-cmd MUST shed queued time-pos events and preserve FIFO of critical events.
	c.enqueueEvent(Event{Event: "property-change", Name: "user-data/uvu-cmd", Data: json.RawMessage(`"toggle_danmaku"`)})

	var got []string
	for len(c.events) > 0 {
		ev := <-c.events
		key := ev.Event
		if ev.Name != "" {
			key += ":" + ev.Name
		}
		got = append(got, key)
	}

	want := []string{
		"file-loaded",
		"property-change:sid",
		"property-change:user-data/uvu-cmd",
	}
	if len(got) != len(want) {
		t.Fatalf("unexpected queued events: got=%v want=%v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("event[%d] mismatch: got=%v want=%v", i, got, want)
		}
	}
}

func TestEnqueueEventDropsOldestWhenAllEventsCritical(t *testing.T) {
	c := &Client{
		events: make(chan Event, 2),
		done:   make(chan struct{}),
	}

	c.enqueueEvent(Event{Event: "file-loaded"})
	c.enqueueEvent(Event{Event: "property-change", Name: "sid", Data: json.RawMessage(`1`)})
	c.enqueueEvent(Event{Event: "property-change", Name: "user-data/uvu-cmd", Data: json.RawMessage(`"esc"`)})

	ev1 := <-c.events
	ev2 := <-c.events
	if ev1.Name != "sid" || ev2.Name != "user-data/uvu-cmd" {
		t.Fatalf("expected oldest critical event dropped on full critical buffer, got %+v, %+v", ev1, ev2)
	}
}
