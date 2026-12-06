package adapters

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"io"
	"log"
	"net/http"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/np1-control-center/ncc/internal/recordingmedia"
)

// MJPEG playback of finalized recordings for clients that cannot decode H.264.
// The broker reads the original MP4 (read-only), feeds H.264 to a low-priority
// GStreamer child in real time, and relays its JPEGs as multipart/x-mixed-replace.
// It never touches the stock recorder or the camera. One conversion runs at a
// time: a new request preempts the previous one.

// MJPEGRuntimeDir is the converter service's private runtime directory; the
// GStreamer plugin registry is cached there so a scan happens once per start.
const MJPEGRuntimeDir = "/run/np1-control-mjpeg"

const (
	mjpegBoundary       = "np1frame"
	mjpegMaxSeconds     = 600
	mjpegGrace          = 20 * time.Second
	mjpegFirstFrame     = 15 * time.Second
	mjpegIdle           = 20 * time.Second
	mjpegSend           = 10 * time.Second
	mjpegPreempt        = 10 * time.Second
	mjpegLead           = 500 * time.Millisecond
	mjpegMissingElement = "no element"
)

var (
	mjpegBinary  = "/usr/bin/gst-launch-1.0"
	mjpegCommand = func(args []string) *exec.Cmd { return exec.Command(mjpegBinary, args...) }
	mjpegEnv     = []string{"PATH=/usr/bin:/bin", "HOME=/nonexistent", "GST_REGISTRY_FORK=no", "GST_REGISTRY_1_0=" + MJPEGRuntimeDir + "/gst-registry.bin"}

	mjpegMu      sync.Mutex
	mjpegCurrent *mjpegRun
)

type mjpegRun struct {
	cancel context.CancelFunc
	done   chan struct{}
}

func mjpegError(w http.ResponseWriter, status int, code, reason string) {
	recordingJSON(w, status, map[string]string{"status": "error", "code": code, "reason": reason})
}

func HandleRecordingMJPEG(w http.ResponseWriter, r *http.Request) {
	if SDStatus().Status != "available" {
		recordingError(w, errors.New("NO_SD"))
		return
	}
	token, e := recordingMountToken(SDRoot)
	if e != nil {
		recordingError(w, e)
		return
	}
	relative, e := recordingPath(r.PathValue("id"), token)
	if e != nil {
		mjpegError(w, 409, "SD_CHANGED", "SDカードまたは録画が変わりました。録画一覧を更新してください")
		return
	}
	opts, e := recordingmedia.ParseMJPEGQuery(r.URL.Query())
	if e != nil {
		mjpegError(w, 400, "INVALID_MJPEG_PARAMETER", "t(0〜86400)・w(640/1280)・fps(1〜15)・q(30〜85)を確認してください")
		return
	}
	root, f, e := OpenSD(relative)
	if e != nil {
		recordingError(w, e)
		return
	}
	defer root.Close()
	defer f.Close()
	st, e := f.Stat()
	if e != nil {
		recordingError(w, e)
		return
	}
	if _, e = ReadRecordingMetadata(f, st.Size()); e != nil {
		mjpegError(w, 409, "RECORDING_NOT_FINALIZED", "録画はまだ確定していません")
		return
	}
	track, e := recordingmedia.ReadVideoTrack(f, st.Size())
	if e != nil {
		mjpegError(w, 422, "UNSUPPORTED_VIDEO", "この録画の映像は変換できません")
		return
	}
	first, e := track.StartIndex(opts.Start)
	if e != nil {
		mjpegError(w, 400, "INVALID_MJPEG_PARAMETER", "tが録画の長さを超えています")
		return
	}
	runMJPEG(w, r, f, track, first, opts)
}

// runMJPEG takes the single conversion slot (preempting any running one) and streams.
func runMJPEG(w http.ResponseWriter, r *http.Request, f io.ReaderAt, track *recordingmedia.VideoTrack, first int, opts recordingmedia.MJPEGOptions) {
	run, ok := acquireMJPEG(r.Context())
	if !ok {
		mjpegError(w, 503, "RESOURCE_BUSY", "別の変換を終了できませんでした")
		return
	}
	defer releaseMJPEG(run)
	remaining := time.Duration((track.Duration()-opts.Start)*float64(time.Second)) + mjpegGrace
	if remaining > mjpegMaxSeconds*time.Second {
		remaining = mjpegMaxSeconds * time.Second
	}
	ctx, stop := context.WithTimeout(run.ctx, remaining)
	defer stop()
	streamMJPEG(ctx, w, f, track, first, opts)
}

type acquired struct {
	*mjpegRun
	ctx context.Context
}

func acquireMJPEG(parent context.Context) (acquired, bool) {
	ctx, cancel := context.WithCancel(parent)
	run := &mjpegRun{cancel: cancel, done: make(chan struct{})}
	mjpegMu.Lock()
	previous := mjpegCurrent
	mjpegMu.Unlock()
	if previous != nil {
		previous.cancel()
		select {
		case <-previous.done:
		case <-time.After(mjpegPreempt):
			cancel()
			return acquired{}, false
		case <-parent.Done():
			cancel()
			return acquired{}, false
		}
	}
	mjpegMu.Lock()
	if mjpegCurrent != previous && mjpegCurrent != nil {
		// Another request won the slot while this one waited.
		mjpegMu.Unlock()
		cancel()
		return acquired{}, false
	}
	mjpegCurrent = run
	mjpegMu.Unlock()
	return acquired{run, ctx}, true
}

func releaseMJPEG(a acquired) {
	a.cancel()
	mjpegMu.Lock()
	if mjpegCurrent == a.mjpegRun {
		mjpegCurrent = nil
	}
	mjpegMu.Unlock()
	close(a.done)
}

type boundedBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *boundedBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if room := 4096 - b.buf.Len(); room > 0 {
		if len(p) < room {
			room = len(p)
		}
		b.buf.Write(p[:room])
	}
	return len(p), nil
}
func (b *boundedBuffer) String() string { b.mu.Lock(); defer b.mu.Unlock(); return b.buf.String() }

func streamMJPEG(ctx context.Context, w http.ResponseWriter, f io.ReaderAt, track *recordingmedia.VideoTrack, first int, opts recordingmedia.MJPEGOptions) {
	num, den := track.FrameRate()
	cmd := mjpegCommand(opts.GStreamerArgs(track.Width, track.Height, num, den))
	if cmd.Env == nil {
		cmd.Env = mjpegEnv
	}
	var stderr boundedBuffer
	cmd.Stderr = &stderr
	confineMJPEG(cmd)
	stdin, e := cmd.StdinPipe()
	if e != nil {
		mjpegError(w, 502, "CONVERTER_FAILED", "変換器を起動できません")
		return
	}
	stdout, e := cmd.StdoutPipe()
	if e != nil {
		mjpegError(w, 502, "CONVERTER_FAILED", "変換器を起動できません")
		return
	}
	if e = cmd.Start(); e != nil {
		code := 502
		if errors.Is(e, os.ErrNotExist) {
			code = 503
		}
		mjpegError(w, code, "CONVERTER_UNAVAILABLE", "変換器を起動できません")
		return
	}
	lowerMJPEGPriority(cmd)
	exited := make(chan struct{})
	go func() { _ = cmd.Wait(); close(exited) }()
	defer func() {
		killMJPEG(cmd)
		<-exited
	}()

	go feedMJPEG(ctx, stdin, f, track, first)

	type frame struct {
		data []byte
		err  error
	}
	frames := make(chan frame, 2)
	go func() {
		defer close(frames)
		reader := bufio.NewReaderSize(stdout, 64<<10)
		for {
			data, err := recordingmedia.ReadJPEG(reader)
			select {
			case frames <- frame{data, err}:
			case <-ctx.Done():
				return
			}
			if err != nil {
				return
			}
		}
	}()

	rc := http.NewResponseController(w)
	started := false
	timer := time.NewTimer(mjpegFirstFrame)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			if !started {
				mjpegError(w, 504, "CONVERTER_TIMEOUT", "変換を開始できませんでした")
			}
			return
		case <-timer.C:
			if !started {
				mjpegError(w, 504, "CONVERTER_TIMEOUT", "変換を開始できませんでした")
			}
			return
		case fr, ok := <-frames:
			if !ok || fr.err != nil {
				if started {
					if ok && fr.err == io.EOF {
						_ = rc.SetWriteDeadline(time.Now().Add(mjpegSend))
						_, _ = io.WriteString(w, "--"+mjpegBoundary+"--\r\n")
						_ = rc.Flush()
					}
					return
				}
				<-waitFor(exited, time.Second)
				log.Printf("MJPEG converter ended before the first frame: %q", stderr.String())
				if strings.Contains(stderr.String(), mjpegMissingElement) {
					mjpegError(w, 503, "CONVERTER_ELEMENT_MISSING", "GStreamerの必要な要素がありません")
				} else {
					mjpegError(w, 502, "CONVERTER_FAILED", "変換に失敗しました")
				}
				return
			}
			if !started {
				started = true
				w.Header().Set("Content-Type", "multipart/x-mixed-replace; boundary="+mjpegBoundary)
				w.Header().Set("Cache-Control", "no-store")
				w.Header().Set("Connection", "close")
				w.WriteHeader(200)
			}
			_ = rc.SetWriteDeadline(time.Now().Add(mjpegSend))
			header := "--" + mjpegBoundary + "\r\nContent-Type: image/jpeg\r\nContent-Length: " + strconv.Itoa(len(fr.data)) + "\r\n\r\n"
			if _, e := io.WriteString(w, header); e != nil {
				return
			}
			if _, e := w.Write(fr.data); e != nil {
				return
			}
			if _, e := io.WriteString(w, "\r\n"); e != nil {
				return
			}
			if e := rc.Flush(); e != nil {
				return
			}
			if !timer.Stop() {
				select {
				case <-timer.C:
				default:
				}
			}
			timer.Reset(mjpegIdle)
		}
	}
}

func waitFor(ch <-chan struct{}, d time.Duration) <-chan struct{} {
	out := make(chan struct{})
	go func() {
		select {
		case <-ch:
		case <-time.After(d):
		}
		close(out)
	}()
	return out
}

// feedMJPEG writes parameter sets and samples at their recording time so the
// conversion costs a steady fraction of a core instead of a burst.
func feedMJPEG(ctx context.Context, stdin io.WriteCloser, f io.ReaderAt, track *recordingmedia.VideoTrack, first int) {
	defer stdin.Close()
	buf := track.ParameterSets()
	begin := time.Now().Add(-mjpegLead)
	base := track.Samples[first].DTS
	for i := first; i < len(track.Samples); i++ {
		s := track.Samples[i]
		due := begin.Add(time.Duration(float64(s.DTS-base) / float64(track.Timescale) * float64(time.Second)))
		if wait := time.Until(due); wait > 0 {
			t := time.NewTimer(wait)
			select {
			case <-t.C:
			case <-ctx.Done():
				t.Stop()
				return
			}
		}
		if ctx.Err() != nil {
			return
		}
		raw := make([]byte, s.Size)
		if _, err := f.ReadAt(raw, s.Offset); err != nil {
			return
		}
		var err error
		if buf, err = track.AnnexB(buf, raw); err != nil {
			return
		}
		if _, err = stdin.Write(buf); err != nil {
			return
		}
		buf = buf[:0]
	}
}

// ---- compact listing -------------------------------------------------

type recordingPageItem struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	Camera   string `json:"camera"`
	Kind     string `json:"kind"`
	StartAt  string `json:"startAt"`
	Duration int    `json:"duration"`
	Size     int64  `json:"size"`
}

// HandleRecordingPage lists finalized clips newest first in small pages.
func HandleRecordingPage(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	for key := range q {
		if key != "offset" && key != "limit" && key != "camera" {
			mjpegError(w, 400, "INVALID_PARAMETER", "不明なパラメーターです")
			return
		}
	}
	offset, e1 := recordingmedia.StrictInt(q, "offset", 0, 0, 100000)
	limit, e2 := recordingmedia.StrictInt(q, "limit", 8, 1, 20)
	camera := q.Get("camera")
	if e1 != nil || e2 != nil || len(q["camera"]) > 1 || (camera != "" && camera != "front" && camera != "in") {
		mjpegError(w, 400, "INVALID_PARAMETER", "offset(0〜100000)・limit(1〜20)・camera(front/in)を確認してください")
		return
	}
	catalog, e := recordings.Catalog(r.Context(), "")
	if e != nil {
		recordingError(w, e)
		return
	}
	items := make([]recordingPageItem, 0, limit)
	seen, more := 0, false
	for i := len(catalog.Clips) - 1; i >= 0; i-- {
		c := catalog.Clips[i]
		if camera != "" && c.Camera != camera {
			continue
		}
		if seen++; seen <= offset {
			continue
		}
		if len(items) == limit {
			more = true
			break
		}
		size, _ := strconv.ParseInt(c.SizeBytes, 10, 64)
		items = append(items, recordingPageItem{c.ID, c.Name, c.Camera, c.Kind, c.StartAt.Format(time.RFC3339), int(c.DurationSeconds + 0.5), size})
	}
	recordingJSON(w, 200, map[string]any{"items": items, "more": more})
}
