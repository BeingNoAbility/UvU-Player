package danmaku

import (
	"fmt"
	"math"
)

type ScrollLaneAllocator struct {
	enterTime []float64
	lastWidth []float32
	lastSpeed []float32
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
		lastSpeed: make([]float32, laneCount),
	}
}

func (a *ScrollLaneAllocator) Allocate(timeSec float64, width float32, speed float32) int {
	lane := a.FindAvailableLane(timeSec, speed)
	if lane >= 0 {
		a.OccupyWithSpeed(lane, timeSec, width, speed)
	}
	return lane
}

// AllocateWithCanvas enforces BOTH right-edge entry spacing AND left-edge overtake prevention
// when consecutive scroll danmaku have different widths (and therefore different speeds for fixed duration).
func (a *ScrollLaneAllocator) AllocateWithCanvas(timeSec float64, width float32, speed float32, canvasW float64) int {
	lane := a.FindAvailableLaneWithCanvas(timeSec, speed, canvasW)
	if lane >= 0 {
		a.OccupyWithSpeed(lane, timeSec, width, speed)
	}
	return lane
}

func (a *ScrollLaneAllocator) FindAvailableLane(timeSec float64, speed float32) int {
	return a.FindAvailableLaneWithCanvas(timeSec, speed, 0)
}

func (a *ScrollLaneAllocator) FindAvailableLaneWithCanvas(timeSec float64, speed float32, canvasW float64) int {
	vB := float64(speed)
	for lane := range a.enterTime {
		prev := a.enterTime[lane]
		if math.IsInf(prev, -1) {
			return lane
		}
		vA := float64(a.lastSpeed[lane])
		if vA <= 0 {
			vA = vB
		}
		wA := float64(a.lastWidth[lane])
		// Condition 1: right-edge entry spacing (A's tail + gap has cleared right edge)
		if (timeSec-prev)*vA < wA {
			continue
		}
		// Condition 2: left-edge exit overtake guard (faster B must not catch slower A before A leaves screen)
		if canvasW > 0 && vB > vA && vA > 0 {
			exitA := prev + (canvasW+wA)/vA
			reachLeftB := timeSec + canvasW/vB
			if reachLeftB < exitA {
				continue
			}
		}
		return lane
	}
	return -1
}

func (a *ScrollLaneAllocator) Occupy(lane int, timeSec float64, width float32) {
	a.OccupyWithSpeed(lane, timeSec, width, 0)
}

func (a *ScrollLaneAllocator) OccupyWithSpeed(lane int, timeSec float64, width float32, speed float32) {
	if lane < 0 || lane >= len(a.enterTime) {
		panic(fmt.Sprintf("scroll danmaku lane out of range: %d", lane))
	}
	a.enterTime[lane] = timeSec
	a.lastWidth[lane] = width
	a.lastSpeed[lane] = speed
}

func (a *ScrollLaneAllocator) Reset() {
	for i := range a.enterTime {
		a.enterTime[i] = math.Inf(-1)
		a.lastWidth[i] = 0
		a.lastSpeed[i] = 0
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
