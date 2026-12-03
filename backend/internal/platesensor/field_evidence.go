package platesensor

import (
	"math"
	"strings"
	"time"

	"github.com/np1-control-center/ncc/internal/plate"
)

// A small crop must earn its own evidence for each optional field. Keep the
// regular-width votes separate: they take precedence and still decide joins.
type fieldEvidence struct {
	values      map[string]int
	strong      map[string]fieldSamples
	first, last time.Time
	lastFrame   string
	overlap     bool
}

type fieldSamples struct {
	count       int
	peak        float64
	first, last time.Time
}

func (f *fieldEvidence) observe(value string, score float64, frame string, at time.Time) {
	f.observeAbove(value, score, frame, at, .80)
}

func (f *fieldEvidence) observeAbove(value string, score float64, frame string, at time.Time, minimum float64) {
	if frame == "" || frame == f.lastFrame || at.IsZero() || !f.last.IsZero() && !at.After(f.last) {
		return
	}
	if f.first.IsZero() {
		f.first = at
	}
	f.lastFrame, f.last = frame, at
	addFieldVotes(&f.values, value, 1)
	if math.IsNaN(score) || score < minimum || score > 1 || f.values[value] == 0 {
		return
	}
	f.add(value, fieldSamples{count: 1, peak: score, first: at, last: at})
}

func (f *fieldEvidence) add(value string, other fieldSamples) {
	if f.strong == nil {
		f.strong = make(map[string]fieldSamples)
	}
	v := f.strong[value]
	v.count += other.count
	v.peak = max(v.peak, other.peak)
	if v.first.IsZero() || other.first.Before(v.first) {
		v.first = other.first
	}
	if other.last.After(v.last) {
		v.last = other.last
	}
	f.strong[value] = v
}

func (f *fieldEvidence) merge(other fieldEvidence) {
	if other.first.IsZero() {
		return
	}
	// Overlapping fragments may include two reads from the same exposure.
	f.overlap = f.overlap || other.overlap || !f.first.IsZero() && !other.first.After(f.last) && !f.first.After(other.last)
	if f.first.IsZero() || other.first.Before(f.first) {
		f.first = other.first
	}
	if other.last.After(f.last) {
		f.last, f.lastFrame = other.last, other.lastFrame
	}
	for value, n := range other.values {
		addFieldVotes(&f.values, value, n)
		if v, ok := other.strong[value]; ok && f.values[value] > 0 {
			f.add(value, v)
		}
	}
}

// A vehicle can cross the normal width threshold between two clear exposures.
// Only bridge the two width groups when every non-empty vote agrees and
// the narrow group contains a particularly confident reading.
func (f fieldEvidence) acrossWidths(wide, strongWide map[string]int) string {
	if f.overlap || len(wide) != 1 || len(f.values) != 1 {
		return ""
	}
	for value := range wide {
		if strongWide[value] > 0 && f.strong[value].peak >= .85 {
			return value
		}
	}
	return ""
}

// A complete three-character class may repeat with one moderately confident
// character. Require an unopposed sequence on five separate, verified exposures.
func (f fieldEvidence) consistentClass(narrow, wide map[string]int) string {
	if f.overlap || len(f.values) != 1 || len(narrow) != 1 || len(wide) > 1 {
		return ""
	}
	for value, v := range f.strong {
		if narrow[value] > 0 && (len(wide) == 0 || wide[value] > 0) && v.count >= 5 &&
			v.peak >= .75 && v.last.Sub(v.first) >= 700*time.Millisecond {
			return value
		}
	}
	return ""
}

func (f fieldEvidence) consensus(wide map[string]int, minShare float64, classification bool) string {
	if f.overlap || len(f.strong) == 0 {
		return ""
	}
	value := plate.FieldConsensus(f.values, max(.85, minShare))
	v := f.strong[value]
	span := v.last.Sub(v.first)
	brief := v.count >= 3 && v.peak >= .90 && span >= 500*time.Millisecond
	sustained := v.count >= 8 && span >= 2*time.Second && plate.FieldConsensus(f.values, max(.95, minShare)) == value
	if !brief && !sustained {
		return ""
	}
	for alternative := range f.strong {
		if alternative != value && !(classification && sustained && incompleteClassRead(alternative, value)) {
			return ""
		}
	}
	for alternative := range wide {
		if alternative != value {
			return ""
		}
	}
	return value
}

// Every surviving character in a truncated classification must appear in
// order in the complete three-character read; a substituted digit conflicts.
func incompleteClassRead(partial, complete string) bool {
	if len(complete) != 3 || len(partial) == 0 || len(partial) >= 3 {
		return false
	}
	for i := range len(partial) {
		at := strings.IndexByte(complete, partial[i])
		if at < 0 {
			return false
		}
		complete = complete[at+1:]
	}
	return true
}

// One- and two-character classifications are valid. Abstain only when the
// whole-plate reader repeatedly sees a longer prefix match AND a longer
// classification with that prefix has itself been read on multiple frames.
func classLengthDisputed(value string, values, conflicts map[string]int) bool {
	if len(value) == 0 || len(value) >= 3 || conflicts[value] < 2 {
		return false
	}
	longerReads := 0
	for longer, count := range values {
		if len(longer) > len(value) && strings.HasPrefix(longer, value) {
			longerReads += count
		}
	}
	return longerReads >= 2
}

// A field independently confirmed by two readers in one exposure may fill a
// stable number track. Any contradictory reading still forces abstention.
func provenField(proofs, wide, narrow map[string]int) string {
	if len(proofs) != 1 {
		return ""
	}
	for value, count := range proofs {
		if value == "" || count < 1 {
			return ""
		}
		for alternative, n := range wide {
			if n > 0 && alternative != value {
				return ""
			}
		}
		for alternative, n := range narrow {
			if n > 0 && alternative != value {
				return ""
			}
		}
		return value
	}
	return ""
}

// A complete text-model field already requires a high per-character score.
// On a stable, independently verified serial track, keep one such late read
// when every other view either agrees or abstains.  This is deliberately more
// conservative for kana and regions, where a plausible wrong glyph is common.
func strongTextField(strong map[string]float64, wide, narrow map[string]int, minimum float64) string {
	if len(strong) != 1 {
		return ""
	}
	for value, peak := range strong {
		if value == "" || math.IsNaN(peak) || peak < minimum || peak > 1 {
			return ""
		}
		for alternative, n := range wide {
			if n > 0 && alternative != value {
				return ""
			}
		}
		for alternative, n := range narrow {
			if n > 0 && alternative != value {
				return ""
			}
		}
		return value
	}
	return ""
}
