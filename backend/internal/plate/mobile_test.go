package plate

import (
	"bytes"
	"errors"
	"image"
	jpegcodec "image/jpeg"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestMobileHistorySurvivesRetryAndRestart(t *testing.T) {
	dir := t.TempDir()
	store := NewStore(dir)
	var photo bytes.Buffer
	if err := jpegcodec.Encode(&photo, image.NewRGBA(image.Rect(0, 0, 64, 48)), nil); err != nil {
		t.Fatal(err)
	}
	at := time.Now().UTC()
	settings := DefaultSettings()
	m := MobileObservation{Event: strings.Repeat("a", 32), At: at, Reading: Reading{Number: "1234", Confidence: .91}, Sightings: 2, Box: [4]int{10, 20, 40, 50}, JPEG: photo.Bytes()}
	d := Detection{At: at, Reading: m.Reading, Box: [4]int{10, 20, 120, 60}}
	if result, err := store.Ingest(d, settings, nil); err != nil || !result.New {
		t.Fatal("local record", err, result.Skipped)
	}
	got, err := store.ImportMobile(m, settings)
	if err != nil {
		t.Fatal(err)
	}
	again, err := NewStore(dir).ImportMobile(m, settings)
	if err != nil || again.ID != got.ID {
		t.Fatal("retry", again.ID, err)
	}
	records, _, err := store.List(Query{})
	if err != nil || len(records) != 2 {
		t.Fatal("merged list", len(records), err)
	}
	img, err := store.ImagePath(got.ImageID)
	if err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(img)
	if err != nil || !bytes.Equal(data, photo.Bytes()) {
		t.Fatal("photo", err)
	}
	journal, err := os.ReadFile(filepath.Join(store.recordsDir(), Day(at)+".jsonl"))
	if err != nil || bytes.Count(journal, []byte(got.ID)) != 2 {
		t.Fatal("duplicate journal entry", err)
	}
	m.Revision = 4
	m.Sightings = 4
	m.LastSeen = m.At.Add(time.Second)
	m.Reading.Kana = "Ｙ"
	upgraded, err := NewStore(dir).ImportMobile(m, settings)
	if err != nil || upgraded.ID != got.ID || upgraded.ImageID == got.ImageID || upgraded.Reading.Kana != "Y" {
		t.Fatal(upgraded, err)
	}
	m.Revision = 2
	m.Reading.Kana = ""
	stale, err := store.ImportMobile(m, settings)
	if err != nil || stale.Reading.Kana != "Y" || stale.ImageID != upgraded.ImageID {
		t.Fatal(stale, err)
	}
	m.JPEG = m.JPEG[:len(m.JPEG)/2]
	if _, err := store.ImportMobile(m, settings); !errors.Is(err, ErrMobileInput) {
		t.Fatal("truncated photo accepted")
	}
}
