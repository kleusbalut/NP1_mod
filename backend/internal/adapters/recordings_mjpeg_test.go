package adapters

import (
	"bytes"
	"image"
	"image/jpeg"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/np1-control-center/ncc/internal/recordingmedia"
)

// TestMJPEGHelper stands in for gst-launch-1.0. It consumes stdin and prints JPEGs.
func TestMJPEGHelper(t *testing.T) {
	mode := os.Getenv("NP1_MJPEG_HELPER")
	if mode == "" {
		t.Skip("helper process only")
	}
	switch mode {
	case "missing":
		os.Stderr.WriteString("WARNING: erroneous pipeline: no element \"avdec_h264\"\n")
		os.Exit(1)
	case "fail":
		os.Stderr.WriteString("boom")
		os.Exit(1)
	case "silent":
		time.Sleep(time.Minute)
	}
	var b bytes.Buffer
	_ = jpeg.Encode(&b, image.NewGray(image.Rect(0, 0, 16, 9)), nil)
	go io.Copy(io.Discard, os.Stdin)
	for i := 0; mode == "endless" || i < 3; i++ {
		os.Stdout.Write(b.Bytes())
		time.Sleep(20 * time.Millisecond)
	}
	time.Sleep(50 * time.Millisecond)
	os.Exit(0)
}

func useHelper(t *testing.T, mode string) {
	old := mjpegCommand
	mjpegCommand = func([]string) *exec.Cmd {
		c := exec.Command(os.Args[0], "-test.run=TestMJPEGHelper")
		c.Env = append(os.Environ(), "NP1_MJPEG_HELPER="+mode)
		return c
	}
	t.Cleanup(func() { mjpegCommand = old })
}

func fakeTrack() (*recordingmedia.VideoTrack, []byte) {
	file := []byte{}
	track := &recordingmedia.VideoTrack{Timescale: 1000, NALLengthSize: 4}
	for i := 0; i < 5; i++ {
		sample := []byte{0, 0, 0, 3, 0x65, 1, 2}
		track.Samples = append(track.Samples, recordingmedia.VideoSample{Offset: int64(len(file)), Size: uint32(len(sample)), DTS: int64(i * 33), Key: i == 0})
		file = append(file, sample...)
	}
	return track, file
}

func mjpegServer(t *testing.T) *httptest.Server {
	track, file := fakeTrack()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		runMJPEG(w, r, bytes.NewReader(file), track, 0, recordingmedia.MJPEGOptions{Width: 640, FPS: 10, Quality: 60})
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestMJPEGStreamsMultipartWithExactLengths(t *testing.T) {
	useHelper(t, "frames")
	srv := mjpegServer(t)
	resp, err := http.Get(srv.URL)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 || resp.Header.Get("Content-Type") != "multipart/x-mixed-replace; boundary=np1frame" {
		t.Fatalf("%d %v", resp.StatusCode, resp.Header)
	}
	mr := multipart.NewReader(resp.Body, "np1frame")
	count := 0
	for {
		part, err := mr.NextPart()
		if err == io.EOF {
			break
		}
		if err != nil {
			t.Fatal(err)
		}
		data, _ := io.ReadAll(part)
		if n, _ := strconv.Atoi(part.Header.Get("Content-Length")); n != len(data) || part.Header.Get("Content-Type") != "image/jpeg" {
			t.Fatalf("part header %v len %d", part.Header, len(data))
		}
		if _, err := jpeg.Decode(bytes.NewReader(data)); err != nil {
			t.Fatal(err)
		}
		count++
	}
	if count != 3 {
		t.Fatalf("frames %d", count)
	}
}

func TestMJPEGConverterFailureStatuses(t *testing.T) {
	for mode, want := range map[string]int{"missing": 503, "fail": 502} {
		useHelper(t, mode)
		srv := mjpegServer(t)
		resp, err := http.Get(srv.URL)
		if err != nil {
			t.Fatal(err)
		}
		body, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if resp.StatusCode != want || !strings.Contains(string(body), "CONVERTER") {
			t.Fatalf("%s: %d %s", mode, resp.StatusCode, body)
		}
	}
}

func TestMJPEGNewRequestPreemptsRunningOne(t *testing.T) {
	useHelper(t, "endless")
	srv := mjpegServer(t)
	first, err := http.Get(srv.URL)
	if err != nil {
		t.Fatal(err)
	}
	defer first.Body.Close()
	buf := make([]byte, 64)
	if _, err := io.ReadFull(first.Body, buf); err != nil {
		t.Fatal(err)
	}
	second, err := http.Get(srv.URL)
	if err != nil {
		t.Fatal(err)
	}
	defer second.Body.Close()
	if second.StatusCode != 200 {
		t.Fatalf("second %d", second.StatusCode)
	}
	// The first connection must now end instead of streaming forever.
	done := make(chan struct{})
	go func() { io.Copy(io.Discard, first.Body); close(done) }()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("preempted stream still open")
	}
}

func TestMJPEGClientDisconnectReleasesSlot(t *testing.T) {
	useHelper(t, "endless")
	srv := mjpegServer(t)
	resp, err := http.Get(srv.URL)
	if err != nil {
		t.Fatal(err)
	}
	io.ReadFull(resp.Body, make([]byte, 32))
	resp.Body.Close()
	deadline := time.Now().Add(5 * time.Second)
	for {
		mjpegMu.Lock()
		idle := mjpegCurrent == nil
		mjpegMu.Unlock()
		if idle {
			return
		}
		if time.Now().After(deadline) {
			t.Fatal("slot held after disconnect")
		}
		time.Sleep(20 * time.Millisecond)
	}
}
