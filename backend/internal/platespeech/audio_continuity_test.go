package platespeech

import (
	"encoding/binary"
	"slices"
	"strings"
	"testing"
)

func paddedTone(leadingMS, toneMS, trailingMS int, sample int16) []byte {
	out := silence(leadingMS)
	for range SampleRate * toneMS / 1000 {
		var b [2]byte
		binary.LittleEndian.PutUint16(b[:], uint16(sample))
		out = append(out, b[:]...)
	}
	return append(out, silence(trailingMS)...)
}

func TestCompactGeneratedPCMRemovesOnlyLongEdgeSilence(t *testing.T) {
	in := paddedTone(200, 100, 200, 12000)
	got := compactGeneratedPCM(in)
	wantBytes := (100 + 2*clipPaddingMS) * bytesPerSec / 1000
	if len(got) != wantBytes {
		t.Fatalf("compacted bytes=%d want=%d", len(got), wantBytes)
	}
	if binary.LittleEndian.Uint16(got[:2]) != 0 || binary.LittleEndian.Uint16(got[len(got)-2:]) != 0 {
		t.Fatal("clip edges were not faded to zero")
	}
	peak := int16(0)
	for i := 0; i < len(got); i += 2 {
		v := int16(binary.LittleEndian.Uint16(got[i:]))
		if v > peak {
			peak = v
		}
	}
	if peak != 12000 {
		t.Fatalf("speech peak changed: %d", peak)
	}
	short := []byte{1, 0, 2, 0}
	if compact := compactGeneratedPCM(short); !slices.Equal(compact, short) {
		t.Fatalf("short player fixture changed: %v", compact)
	}
	if compact := compactGeneratedPCM(silence(500)); len(compact) != 0 {
		t.Fatalf("long silent clip retained: %d", len(compact))
	}
}

func TestGeneratedClipJoinHasOneControlledGap(t *testing.T) {
	clip := paddedTone(150, 100, 150, 9000)
	one := appendGeneratedPCM(nil, clip, preparedGapMS)
	two := appendGeneratedPCM(append([]byte(nil), one...), clip, preparedGapMS)
	if len(two) != 2*len(one)+len(silence(preparedGapMS)) {
		t.Fatalf("joined bytes=%d clips=%d gap=%d", len(two), len(one), len(silence(preparedGapMS)))
	}
}

func TestPlanGapDistinguishesPhrasesFromPlateTokens(t *testing.T) {
	tokens := []Part{{Text: "相模", Vocab: true}, {Text: "ご", Vocab: true}, {Text: "まる", Vocab: true}}
	if got := planGapMS(tokens, 1); got != tokenGapMS {
		t.Fatalf("token gap=%d", got)
	}
	withLead := []Part{{Text: "番号を検知しました。"}, {Text: "相模", Vocab: true}, {Text: "ご", Vocab: true}}
	if got := planGapMS(withLead, 1); got != phraseGapMS || planGapMS(withLead, 2) != tokenGapMS {
		t.Fatalf("lead gaps=%d,%d", got, planGapMS(withLead, 2))
	}
	withUpload := []Part{{Upload: "id"}, {Text: "番号を検知しました。"}, {Text: "相模", Vocab: true}}
	if planGapMS(withUpload, 1) != phraseGapMS || planGapMS(withUpload, 2) != phraseGapMS {
		t.Fatalf("upload gaps=%d,%d", planGapMS(withUpload, 1), planGapMS(withUpload, 2))
	}
}

func TestPacatUsesBufferedAnnouncementLatency(t *testing.T) {
	args := pacatArguments(60)
	if !slices.Contains(args, "--latency-msec=500") {
		t.Fatalf("pacat latency is not buffered: %s", strings.Join(args, " "))
	}
	if !slices.Contains(args, "--device=primary") || !slices.Contains(args, "--rate=24000") || !slices.Contains(args, "--channels=1") {
		t.Fatalf("pacat format changed: %s", strings.Join(args, " "))
	}
}
