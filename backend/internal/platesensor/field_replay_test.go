package platesensor

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"image"
	"image/color"
	"image/draw"
	"image/jpeg"
	_ "image/png"
	"os"
	"path/filepath"
	"strconv"
	"testing"
	"time"

	"github.com/np1-control-center/ncc/internal/plate"
)

// TestFieldReplay applies previously captured full-frame engine replies to the
// production tracker and journal. Its optional private inputs stay outside Git.
func TestFieldReplay(t *testing.T) {
	root := os.Getenv("NP1_FIELD_REPLAY")
	if root == "" {
		t.Skip("private replay directory required")
	}
	var samples []struct {
		ID     string
		FPS    float64
		Frames []struct {
			File  string
			Frame int
		}
	}
	load := func(path string, dst any) {
		b, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		if err = json.Unmarshal(b, dst); err != nil {
			t.Fatal(err)
		}
	}
	load(filepath.Join(root, "samples.json"), &samples)
	stage := os.Getenv("NP1_FIELD_STAGE")
	type geometry struct {
		Frame int
		Box   [4]int
	}
	type update struct {
		Reading plate.Reading
		Frame   string
	}
	type snapshot struct {
		Updates  []update
		Geometry []geometry
		Record   plate.Record
		Frame    string
	}
	results := map[string][]snapshot{}
	for _, sample := range samples {
		var replies []EngineReply
		load(filepath.Join(root, stage, sample.ID+".json"), &replies)
		if len(replies) != len(sample.Frames) {
			t.Fatalf("%s: frame count", sample.ID)
		}
		sensor := New(Config{}, nil, nil, nil)
		dir := t.TempDir()
		store := plate.NewStoreWithExternalImages(dir, dir)
		at := time.Now().Add(-time.Hour)
		photos := map[string]string{}
		updates := map[string][]update{}
		history := map[string][]geometry{}
		consume := func() {
			sensor.flushPending(context.Background(), true)
			for _, d := range sensor.queue {
				called := false
				result, e := store.Ingest(d, plate.DefaultSettings(), func(id string) ([]byte, error) {
					index, e := strconv.Atoi(id)
					if e != nil || index < 1 || index > len(sample.Frames) {
						return nil, fmt.Errorf("unknown frame %q", id)
					}
					file, e := os.Open(filepath.Join(root, "frames", sample.ID, sample.Frames[index-1].File))
					if e != nil {
						return nil, e
					}
					defer file.Close()
					im, _, e := image.Decode(file)
					if e != nil {
						return nil, e
					}
					var output bytes.Buffer
					e = jpeg.Encode(&output, im, &jpeg.Options{Quality: 85})
					called = e == nil
					return output.Bytes(), e
				})
				if e != nil {
					t.Fatal(e)
				}
				if called {
					photos[result.Record.ImageID] = d.Frame
				}
				if result.Skipped == "" && result.Record.ID != "" {
					u := update{result.Record.Reading, photos[result.Record.ImageID]}
					list := updates[result.Record.ID]
					if len(list) == 0 || list[len(list)-1] != u {
						updates[result.Record.ID] = append(list, u)
					}
				}
			}
			sensor.queue = nil
		}
		buf := make([]byte, FrameBytes)
		for i, f := range sample.Frames {
			path := filepath.Join(root, "frames", sample.ID, f.File)
			file, e := os.Open(path)
			if e != nil {
				t.Fatal(e)
			}
			im, _, e := image.Decode(file)
			file.Close()
			if e != nil {
				t.Fatal(e)
			}
			if im.Bounds().Dx() != 1920 || im.Bounds().Dy() != 1080 {
				t.Fatal(path)
			}
			rgb := image.NewRGBA(im.Bounds())
			draw.Draw(rgb, rgb.Bounds(), im, im.Bounds().Min, draw.Src)
			for pixel := 0; pixel < 1920*1080; pixel++ {
				k := 4 * pixel
				l, _, _ := color.RGBToYCbCr(rgb.Pix[k], rgb.Pix[k+1], rgb.Pix[k+2])
				buf[pixel] = uint8(16 + (219*int(l)+127)/255)
			}
			now := at.Add(time.Duration(float64(f.Frame-sample.Frames[0].Frame) / sample.FPS * float64(time.Second)))
			for _, track := range sensor.observeFrame(now, now, replies[i].Plates, strconv.Itoa(i+1), buf) {
				history[track.id] = append(history[track.id], geometry{i, track.box})
			}
			consume()
		}
		sensor.finishTracks(at.Add(time.Minute), true)
		consume()
		rows, err := store.ListAll(plate.Query{})
		if err != nil {
			t.Fatal(err)
		}
		for _, r := range rows {
			results[sample.ID] = append(results[sample.ID], snapshot{updates[r.ID], history[r.ID], r, photos[r.ImageID]})
		}
		if _, ok := results[sample.ID]; !ok {
			results[sample.ID] = []snapshot{}
		}
	}
	data, err := json.Marshal(results)
	if err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(root, fmt.Sprintf("%s-records.json", stage)), data, 0600); err != nil {
		t.Fatal(err)
	}
}
