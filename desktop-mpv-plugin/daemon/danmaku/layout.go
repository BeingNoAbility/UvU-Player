package danmaku

import (
	"fmt"
	"math"
)

type ScrollLaneAllocator struct {
	enterTime []float64
	lastWidth []float32
}

func NewScrollLaneAllocator(laneCount int) *ScrollLaneAllocator {
	if laneCount < 1 {
		laneCount = 1
	}
	et := make([]float64, laneCount)
	for i := range et {
		et[i] = math.Inf(-1)
	}
	return &ScrollLaneAllocator{
		enterTime: et,
		lastWidth: make([]float32, laneCount),
	}
}

func (a *ScrollLaneAllocator) Allocate(timeSec float64, width float32, speed float32) int {
	lane := a.FindAvailableLane(timeSec, speed)
	if lane >= 0 {
		a.Occupy(lane, timeSec, width)
	}
	return lane
}

func (a *ScrollLaneAllocator) FindAvailableLane(timeSec float64, speed float32) int {
	for lane := range a.enterTime {
		prev := a.enterTime[lane]
		if math.IsInf(prev, -1) || (timeSec-prev)*float64(speed) >= float64(a.lastWidth[lane]) {
			return lane
		}
	}
	return -1
}

func (a *ScrollLaneAllocator) Occupy(lane int, timeSec float64, width float32) {
	if lane < 0 || lane >= len(a.enterTime) {
		panic(fmt.Sprintf("scroll danmaku lane out of range: %d", lane))
	}
	a.enterTime[lane] = timeSec
	a.lastWidth[lane] = width
}

func (a *ScrollLaneAllocator) Reset() {
	for i := range a.enterTime {
		a.enterTime[i] = math.Inf(-1)
		a.lastWidth[i] = 0
	}
}

type FixedLaneAllocator struct {
	occupiedUntil []float64
}

func NewFixedLaneAllocator(laneCount int) *FixedLaneAllocator {
	if laneCount < 1 {
		laneCount = 1
	}
	ou := make([]float64, laneCount)
	for i := range ou {
		ou[i] = math.Inf(-1)
	}
	return &FixedLaneAllocator{
		occupiedUntil: ou,
	}
}

func (a *FixedLaneAllocator) Allocate(timeSec float64, durationSec float64) int {
	lane := a.FindAvailableLane(timeSec)
	if lane >= 0 {
		a.Occupy(lane, timeSec, durationSec)
	}
	return lane
}

func (a *FixedLaneAllocator) FindAvailableLane(timeSec float64) int {
	for lane := range a.occupiedUntil {
		if a.occupiedUntil[lane] <= timeSec {
			return lane
		}
	}
	return -1
}

func (a *FixedLaneAllocator) Occupy(lane int, timeSec float64, durationSec float64) {
	if lane < 0 || lane >= len(a.occupiedUntil) {
		panic(fmt.Sprintf("fixed danmaku lane out of range: %d", lane))
	}
	a.occupiedUntil[lane] = timeSec + durationSec
}

func (a *FixedLaneAllocator) Reset() {
	for i := range a.occupiedUntil {
		a.occupiedUntil[i] = math.Inf(-1)
	}
}
