// Package platesensor is the plate-recognition sensor process. It reads the
// stock front-camera export, passes frames to an inference helper, joins
// each plate with the stock GNSS fix and serves the results on a Unix socket
// to the NCC server. It never opens camera devices or changes stock state.
package platesensor

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"sync"
	"time"

	"github.com/np1-control-center/ncc/internal/plate"
)

type Config struct {
	StateDir   string // NCC state dir; plate/settings.json gates processing
	ModelDir   string // detector.tflite, ocr.tflite, plate-model.json
	EnginePath string
	Socket     string
	FPS        float64
	Threads    int
}

// Model files the engine needs. Missing files are reported, never faked.
var ModelFiles = []string{"detector.tflite", "ocr.tflite", "plate-model.json"}

const (
	maxQueued     = 2000
	maxBatch      = 500
	frameRingSize = 24 // ~75 MB of NV12; detections wait up to locateWait for GNSS
	frameTTL      = 90 * time.Second
	locateWait    = 8 * time.Second
	// PP-OCR may refine several detected plates in one frame. Give the
	// bounded, synchronous request time to finish on the CPU fallback.
	engineTimeout   = 20 * time.Second
	engineStartup   = 30 * time.Second
	settingsPoll    = 5 * time.Second
	restartBackoff  = 10 * time.Second
	cameraFrameWait = 3 * time.Second
	cameraPollRetry = 12 * time.Millisecond
)

// Locator returns the stock GNSS fix for a time, or nil when none is valid.
type Locator func(ctx context.Context, at time.Time) *plate.Location

type EngineStarter func(ctx context.Context) (Engine, error)

type Status struct {
	InputSource     string     `json:"inputSource,omitempty"`
	State           string     `json:"state"`
	Reason          string     `json:"reason,omitempty"`
	Instance        string     `json:"instance"`
	Engine          string     `json:"engine,omitempty"`
	Backend         string     `json:"backend,omitempty"`
	FPS             float64    `json:"fps,omitempty"`
	LastFrameAt     *time.Time `json:"lastFrameAt,omitempty"`
	OCRQueuePending int        `json:"ocrQueuePending"`
	OCRCompleted    uint64     `json:"ocrCompleted"`
	OCRDropped      uint64     `json:"ocrDropped"`
	OCRSuppressed   uint64     `json:"ocrSuppressed"`
}

type pending struct {
	det   plate.Detection
	since time.Time
}

type storedFrame struct {
	data    []byte
	expires time.Time
	readers int
}

type pendingOCRTrack struct {
	id  string
	box [4]int
}

type pendingOCRFrame struct {
	at, finished time.Time
	tracks       []pendingOCRTrack
}

type Sensor struct {
	cfg           Config
	source        FrameSource
	locate        Locator
	start         EngineStarter
	clock         func() time.Time
	tracks        []*plateTrack
	recentTracks  []*plateTrack
	minConfidence float64
	fields        fieldPolicy
	lastInput     time.Time

	openingHistory []openingFragment

	mu         sync.Mutex
	status     Status
	queue      []plate.Detection
	seq        uint64
	pending    []pending
	frames     map[string]*storedFrame
	order      []string
	recycle    []byte
	frameSeq   uint64
	processed  []time.Time
	ocrPending map[uint64]pendingOCRFrame
}

func New(cfg Config, source FrameSource, locate Locator, start EngineStarter) *Sensor {
	// The start time makes every process's instance distinct even if two random draws met.
	b := make([]byte, 6)
	_, _ = rand.Read(b)
	binary.BigEndian.PutUint16(b[:2], uint16(time.Now().UnixNano()))
	if cfg.FPS <= 0 {
		cfg.FPS = 4
	}
	return &Sensor{cfg: cfg, source: source, locate: locate, start: start, clock: time.Now, minConfidence: ReadMinConfidence(cfg.StateDir),
		fields: readFieldPolicy(cfg.StateDir),
		status: Status{State: "starting", Instance: hex.EncodeToString(b)}, frames: map[string]*storedFrame{},
		ocrPending: map[uint64]pendingOCRFrame{}}
}

// SetClock replaces the wall clock (replay of recorded clips uses recording time).
func (s *Sensor) SetClock(clock func() time.Time) { s.clock = clock }

func (s *Sensor) setStatus(state, reason string) {
	s.mu.Lock()
	s.status.State, s.status.Reason = state, reason
	if state != "running" {
		s.status.FPS = 0
		s.status.InputSource = ""
	}
	s.mu.Unlock()
}

func (s *Sensor) enabled() bool {
	b, e := os.ReadFile(filepath.Join(s.cfg.StateDir, "plate", "settings.json"))
	if e != nil {
		return false
	}
	var v struct {
		Enabled bool `json:"enabled"`
	}
	return json.Unmarshal(b, &v) == nil && v.Enabled
}

// ReadMinConfidence returns the configured recording confidence floor (0.3–0.99),
// defaulting to 0.6 when unset or unreadable.
func ReadMinConfidence(stateDir string) float64 {
	b, e := os.ReadFile(filepath.Join(stateDir, "plate", "settings.json"))
	if e != nil {
		return 0.6
	}
	var v struct {
		MinConfidence float64 `json:"minConfidence"`
	}
	if json.Unmarshal(b, &v) != nil || v.MinConfidence < 0.3 || v.MinConfidence > 0.99 {
		return 0.6
	}
	return v.MinConfidence
}

type fieldPolicy struct {
	explicitWidth bool
	MinWidth      int     `json:"fieldMinWidth"`
	MinShare      float64 `json:"fieldMinShare"`
}

func readFieldPolicy(stateDir string) fieldPolicy {
	defaults := fieldPolicy{MinWidth: plate.FieldMinWidth, MinShare: plate.DefaultFieldMinShare}
	b, err := os.ReadFile(filepath.Join(stateDir, "plate", "settings.json"))
	var policy fieldPolicy
	if err != nil || json.Unmarshal(b, &policy) != nil {
		return defaults
	}
	policy.explicitWidth = policy.MinWidth > 0 && policy.MinWidth <= FrameWidth
	if !policy.explicitWidth {
		policy.MinWidth = defaults.MinWidth
	}
	if policy.MinShare < .5 || policy.MinShare > 1 {
		policy.MinShare = defaults.MinShare
	}
	return policy
}

// readiness explains why recognition cannot run, or returns "" when it can.
func (s *Sensor) readiness() (state, reason string) {
	if !s.enabled() {
		return "idle", "記録が停止中のため認識していません"
	}
	if st, e := os.Stat(s.cfg.EnginePath); e != nil || !st.Mode().IsRegular() {
		return "engine-missing", "認識エンジンが導入されていません"
	}
	for _, name := range ModelFiles {
		if st, e := os.Stat(filepath.Join(s.cfg.ModelDir, name)); e != nil || !st.Mode().IsRegular() || st.Size() == 0 {
			return "model-missing", "認識モデルが導入されていません（" + name + "）"
		}
	}
	return "", ""
}

// Run processes frames until ctx ends.
func (s *Sensor) Run(ctx context.Context) {
	var engine Engine
	recovery, _ := s.source.(*recoveringFront)
	if recovery != nil {
		defer recovery.reset()
	}
	defer func() {
		if engine != nil {
			engine.Close()
		}
	}()
	buf := make([]byte, FrameBytes+stampBytes)
	interval := time.Duration(float64(time.Second) / s.cfg.FPS)
	var checkedAt, retryAt, nextMaintenance time.Time
	ready := false
	activeMinConf := ReadMinConfidence(s.cfg.StateDir)
	for ctx.Err() == nil {
		started := time.Now()
		pollInterval := interval
		now := s.clock()
		// Keep GNSS lookups and queued-record work on the regular cadence.
		if !started.Before(nextMaintenance) {
			s.finishTracks(now, false)
			s.flushPending(ctx, false)
			s.expireFrames(time.Now())
			nextMaintenance = started.Add(interval)
		}
		if now.Sub(checkedAt) >= settingsPoll {
			checkedAt = now
			if policy := readFieldPolicy(s.cfg.StateDir); s.fields != policy {
				s.finishTracks(now, true)
				s.fields = policy
			}
			state, reason := s.readiness()
			ready = state == ""
			if !ready {
				if recovery != nil {
					recovery.reset()
				}
				if engine != nil {
					s.finishTracks(now, true)
					clear(s.ocrPending)
					engine.Close()
					engine = nil
				}
				s.setStatus(state, reason)
			} else if nextMinConf := ReadMinConfidence(s.cfg.StateDir); nextMinConf != activeMinConf {
				activeMinConf = nextMinConf
				if engine != nil {
					s.finishTracks(now, true)
					clear(s.ocrPending)
					engine.Close()
					engine = nil
				}
			}
		}
		if ready && engine == nil && !now.Before(retryAt) {
			activeMinConf = ReadMinConfidence(s.cfg.StateDir)
			s.minConfidence = activeMinConf
			s.setStatus("starting", "認識エンジンを起動しています")
			e2, e := s.start(ctx)
			if e != nil {
				log.Printf("plate engine start failed: %v", e)
				s.setStatus("error", "認識エンジンを起動できませんでした")
				retryAt = now.Add(restartBackoff)
			} else {
				engine = e2
				s.lastInput = s.clock()
				info := engine.Info()
				s.mu.Lock()
				s.status.Engine, s.status.Backend = info.Engine, info.Backend
				s.status.OCRQueuePending, s.status.OCRCompleted, s.status.OCRDropped, s.status.OCRSuppressed = 0, 0, 0, 0
				s.mu.Unlock()
				s.setStatus("starting", "最初の前方フレームを待っています")
			}
		}
		if ready && engine != nil {
			previousFrame := s.frameSeq
			if e := s.step(ctx, engine, buf); e != nil {
				if errors.Is(e, errEndOfReplay) {
					log.Print("plate replay finished; still serving detections and frames")
					break // the replay server can still serve the finished results
				}
				log.Printf("plate engine failed: %v", e)
				s.finishTracks(s.clock(), true)
				clear(s.ocrPending)
				engine.Close()
				engine = nil
				s.setStatus("error", "認識エンジンが応答しません。再起動します")
				retryAt = s.clock().Add(restartBackoff)
			} else if s.frameSeq == previousFrame && now.Sub(s.lastInput) < cameraFrameWait {
				// A recent export can miss this poll by a few milliseconds. Retry
				// the file read without changing the cadence after inference.
				pollInterval = min(interval, cameraPollRetry)
			}
		}
		// FPS is the interval between frame starts. An expensive frame already
		// consumed that interval, and the source can return the newest frame.
		if wait := time.Until(started.Add(pollInterval)); wait > 0 {
			select {
			case <-ctx.Done():
			case <-time.After(wait):
			}
		}
	}
	s.finishTracks(s.clock(), true)
	clear(s.ocrPending)
	s.flushPending(context.Background(), true)
}

// step processes one new frame. Frame-source errors are reported in the
// status but do not restart the engine.
func (s *Sensor) step(ctx context.Context, engine Engine, buf []byte) error {
	if process, ok := engine.(mappedFrameEngine); ok {
		switch s.source.(type) {
		case *ExportSource, *recoveringFront:
			used, err := process.withMappedFrame(func(frame []byte, infer frameProcessor) error {
				return s.stepFrame(ctx, infer, frame)
			})
			if used {
				return err
			}
		}
	}
	return s.stepFrame(ctx, engine.Process, buf)
}

func (s *Sensor) stepFrame(ctx context.Context, process frameProcessor, buf []byte) error {
	_, ok, e := s.source.Next(buf)
	if errors.Is(e, errEndOfReplay) {
		return e
	}
	if e != nil {
		s.processed = nil
		s.setStatus("camera-waiting", "認識用のカメラ画像を取得できません")
		return nil
	}
	at := s.clock()
	if !ok {
		if s.lastInput.IsZero() {
			s.lastInput = at
		}
		if at.Sub(s.lastInput) >= cameraFrameWait {
			s.processed = nil
			s.setStatus("camera-waiting", "認識用のカメラ画像が更新されていません")
		}
		return nil
	}
	s.lastInput = at
	s.finishTracks(at, false)
	s.mu.Lock()
	s.frameSeq++
	seq := s.frameSeq
	s.mu.Unlock()
	callCtx, cancel := context.WithTimeout(ctx, engineTimeout)
	reply, e := process(callCtx, seq, buf, FrameWidth, FrameHeight)
	cancel()
	if e != nil {
		return e
	}
	s.mu.Lock()
	s.status.LastFrameAt = &at
	if live, ok := s.source.(*recoveringFront); ok {
		s.status.InputSource = live.active
	}
	s.status.State, s.status.Reason = "running", ""
	if reply.Backend != "" {
		s.status.Backend = reply.Backend
	}
	s.status.OCRQueuePending = reply.OCRPending
	s.status.OCRCompleted += uint64(len(reply.OCR))
	s.status.OCRDropped += uint64(len(reply.OCRDropped))
	s.status.OCRSuppressed += reply.OCRSuppressed
	s.processed = append(s.processed, at)
	for len(s.processed) > 0 && at.Sub(s.processed[0]) > 10*time.Second {
		s.processed = s.processed[1:]
	}
	if elapsed := at.Sub(s.processed[0]).Seconds(); elapsed > 0 {
		s.status.FPS = float64(len(s.processed)-1) / elapsed
	}
	s.mu.Unlock()
	if len(reply.OCRDropped) != 0 {
		log.Printf("plate OCR queue dropped %d stale frame(s); newest detection continues", len(reply.OCRDropped))
	}
	if reply.Error != "" {
		log.Printf("plate engine frame error: %s", reply.Error)
		return nil
	}
	for _, dropped := range reply.OCRDropped {
		delete(s.ocrPending, dropped)
	}
	for _, completed := range reply.OCR {
		if completed.Error != "" {
			log.Printf("plate OCR frame %d error: %s", completed.Seq, completed.Error)
			delete(s.ocrPending, completed.Seq)
			continue
		}
		s.observeOCR(completed)
	}
	frameID := strconv.FormatUint(seq, 10)
	var detections []EnginePlate
	for _, p := range reply.Plates {
		if p.Box[2] > 0 && p.Box[3] > 0 {
			detections = append(detections, p)
		}
	}
	finished := s.clock()
	tracks := s.observeFrame(at, finished, detections, frameID, buf[:FrameBytes])
	if reply.OCRQueued && len(tracks) != 0 {
		s.keepFrame(frameID, buf[:FrameBytes])
		s.ocrPending[seq] = pendingOCRFrame{at: at, finished: finished, tracks: tracks}
	}
	return nil
}

func (s *Sensor) observeFrame(at, finished time.Time, detections []EnginePlate, frameID string, data []byte) []pendingOCRTrack {
	assigned := assignTracks(s.tracks, at, detections)
	continueRecedingTracks(s.tracks, at, detections, assigned)
	detections, assigned = collapseOverlappingDetections(detections, assigned)
	for i := range detections {
		detection := &detections[i]
		if needsContinuityView(s.tracks, assigned[i], at, detection.Box) {
			if len(detection.continuityView) != appearanceWidth*appearanceHeight {
				detection.continuityView = sampleVehicleView(data, detection.Box)
			}
		} else {
			detection.continuityView = nil
		}
	}
	for _, track := range s.tracks {
		track.misses++
	}
	keep := false
	ocrTracks := make([]pendingOCRTrack, len(detections))
	for i, detection := range detections {
		var track *plateTrack
		if assigned[i] >= 0 {
			track = s.tracks[assigned[i]]
		} else if len(s.tracks) < trackLimit {
			id := "pt-" + s.status.Instance + "-" + frameID + "-" + strconv.Itoa(i)
			track = &plateTrack{id: id, first: at, fieldPolicy: s.fields}
			s.tracks = append(s.tracks, track)
		} else {
			continue
		}
		ocrTracks[i] = pendingOCRTrack{id: track.id, box: detection.Box}
		if len(detection.appearance) != appearanceWidth*appearanceHeight && len(detection.NumberScores) != 0 {
			if detection.Box[2] >= 35 && len(detection.continuityView) == appearanceWidth*appearanceHeight {
				detection.appearance = detection.continuityView
			} else {
				detection.appearance = plateAppearance(data, detection.Box)
			}
		}
		track.openingView = nil
		if track.sent == 0 && settledOpeningBox(detection.Box) {
			track.openingView = detection.appearance
			if len(track.openingView) != appearanceWidth*appearanceHeight {
				track.openingView = sampleVehicleView(data, detection.Box)
			}
		}
		keep = track.observe(at, finished, detection, frameID, s.minConfidence) || keep
	}
	if keep {
		s.keepFrame(frameID, data)
	}
	s.linkOpeningFragments(at, detections)
	s.tracks = completePassingTails(s.tracks, at)
	s.tracks = rejoinTracks(s.tracks, s.recentTracks)
	for _, track := range s.tracks {
		if track.misses == 0 && !waitingForAppearance(track, s.tracks, s.recentTracks) {
			s.publishTrack(track, false)
		}
	}
	s.finishTracks(at, false)
	s.expireFrames(time.Now())
	return ocrTracks
}

func (s *Sensor) observeOCR(reply EngineOCRReply) {
	pending, ok := s.ocrPending[reply.Seq]
	delete(s.ocrPending, reply.Seq)
	if !ok {
		return
	}
	frameID := strconv.FormatUint(reply.Seq, 10)
	frame := s.acquireFrame(frameID)
	if frame != nil {
		defer s.releaseFrame(frameID, frame)
	}
	used := make([]bool, len(pending.tracks))
	for _, detection := range reply.Plates {
		best, bestScore := -1, -1.0
		for i, candidate := range pending.tracks {
			if used[i] || candidate.id == "" {
				continue
			}
			iou := intersectionOverUnion(detection.Box, candidate.box)
			distance := stationaryDistance(detection.Box, candidate.box)
			score := iou - .08*distance
			if (iou >= .20 || distance <= .55) && score > bestScore {
				best, bestScore = i, score
			}
		}
		if best < 0 {
			continue
		}
		used[best] = true
		track := s.trackByID(pending.tracks[best].id)
		if track == nil {
			continue
		}
		if frame != nil {
			data := frame.data
			detection.continuityView = sampleVehicleView(data, detection.Box)
			if len(detection.NumberScores) != 0 {
				detection.appearance = plateAppearance(data, detection.Box)
			}
		}
		track.observeOCR(pending.at, pending.finished, detection, frameID, s.minConfidence)
		if !waitingForAppearance(track, s.tracks, s.recentTracks) {
			s.publishTrack(track, false)
		}
	}
}

func (s *Sensor) trackByID(id string) *plateTrack {
	for _, tracks := range [2][]*plateTrack{s.tracks, s.recentTracks} {
		for _, track := range tracks {
			if track != nil && track.id == id {
				return track
			}
		}
	}
	return nil
}

func (s *Sensor) finishTracks(now time.Time, all bool) {
	if all {
		s.openingHistory = nil
	}
	recent := s.recentTracks[:0]
	for _, track := range s.recentTracks {
		if !all && track != nil && !now.Before(track.last) && now.Sub(track.last) <= trackRetention(track) {
			recent = append(recent, track)
		}
	}
	clear(s.recentTracks[len(recent):])
	remaining := s.tracks[:0]
	for _, track := range s.tracks {
		if !all && s.trackHasPendingOCR(track.id) {
			remaining = append(remaining, track)
			continue
		}
		noEvidence := track.support == 0 && (track.missed(now) || !now.Before(track.finished.Add(trackGap)))
		if all || !now.Before(track.finished.Add(trackRejoinGap+trackReadGrace)) || now.Before(track.last) || noEvidence {
			s.publishTrack(track, true)
			if !all {
				s.keepOpeningFragment(track, now)
			}
			if !all && !now.Before(track.last) && now.Sub(track.last) <= trackRetention(track) &&
				track.canRemainRecent() {
				recent = append(recent, track)
			}
		} else {
			remaining = append(remaining, track)
		}
	}
	clear(s.tracks[len(remaining):])
	s.tracks = remaining
	if excess := len(recent) - trackRecentLimit; excess > 0 {
		copy(recent, recent[excess:])
		clear(recent[trackRecentLimit:])
		recent = recent[:trackRecentLimit]
	}
	s.recentTracks = recent
}

func (s *Sensor) trackHasPendingOCR(id string) bool {
	for _, frame := range s.ocrPending {
		for _, track := range frame.tracks {
			if track.id == id {
				return true
			}
		}
	}
	return false
}

func (s *Sensor) publishTrack(track *plateTrack, final bool) {
	d, ok := track.detection(final)
	if !ok {
		return
	}
	track.applyOpeningStart(&d)
	s.mu.Lock()
	defer s.mu.Unlock()
	if f, ok := s.frames[d.Frame]; ok {
		f.expires = time.Now().Add(frameTTL)
		for i, id := range s.order {
			if id == d.Frame {
				copy(s.order[i:], s.order[i+1:])
				s.order[len(s.order)-1] = id
				break
			}
		}
	} else {
		d.Frame = ""
	}
	for i, p := range s.pending {
		if p.det.Track.ID == track.id {
			d.Track.Update = p.det.Track.Update
			s.pending[i].det = d
			return
		}
	}
	s.pending = append(s.pending, pending{det: d, since: d.At})
}

func (s *Sensor) keepFrame(id string, data []byte) {
	s.mu.Lock()
	defer s.mu.Unlock()
	// Reuse an evicted frame only after its last JPEG reader has released it.
	copyData := s.recycle[:0]
	s.recycle = nil
	copyData = append(copyData, data...)
	// Cache lifetime follows elapsed time even when replay jumps to another day.
	s.frames[id] = &storedFrame{data: copyData, expires: time.Now().Add(frameTTL)}
	s.order = append(s.order, id)
}

func (s *Sensor) expireFrames(now time.Time) {
	s.mu.Lock()
	defer s.mu.Unlock()
	// Keep the current representative and frames awaiting a GNSS fix.
	pinned := map[string]bool{}
	for _, track := range s.tracks {
		best := track.representative()
		pinned[best.frame] = true
		pinned[track.votes[best.reading.Number].photo.frame] = true
	}
	for _, p := range s.pending {
		pinned[p.det.Frame] = true
	}
	for seq := range s.ocrPending {
		pinned[strconv.FormatUint(seq, 10)] = true
	}
	order := s.order[:0]
	count := len(s.order)
	for _, id := range s.order {
		frame := s.frames[id]
		if frame == nil {
			count--
			continue
		}
		if !pinned[id] && (count > frameRingSize || !now.Before(frame.expires)) {
			delete(s.frames, id)
			count--
			if frame.readers == 0 && s.recycle == nil {
				s.recycle = frame.data
			}
		} else {
			order = append(order, id)
		}
	}
	s.order = order
	if len(order) == 0 {
		s.recycle = nil
	}
}

func (s *Sensor) acquireFrame(id string) *storedFrame {
	s.mu.Lock()
	defer s.mu.Unlock()
	frame := s.frames[id]
	if frame != nil {
		frame.readers++
	}
	return frame
}

func (s *Sensor) releaseFrame(id string, frame *storedFrame) {
	s.mu.Lock()
	defer s.mu.Unlock()
	frame.readers--
	if frame.readers == 0 && s.frames[id] != frame && s.recycle == nil && len(s.order) != 0 {
		s.recycle = frame.data
	}
}

// flushPending publishes detections once a GNSS fix is known or the wait
// expires. The stock NMEA sidecar can lag the camera by a few seconds.
func (s *Sensor) flushPending(ctx context.Context, all bool) {
	s.mu.Lock()
	items := s.pending
	s.pending = nil
	s.mu.Unlock()
	now := s.clock()
	keep := []pending{}
	ready := []plate.Detection{}
	for _, p := range items {
		if s.locate != nil {
			p.det.Location = s.locate(ctx, p.det.At)
		}
		if s.locate == nil || p.det.Location != nil || all || now.Sub(p.since) >= locateWait {
			ready = append(ready, p.det)
		} else {
			keep = append(keep, p)
		}
	}
	s.mu.Lock()
	s.pending = append(keep, s.pending...)
	for _, d := range ready {
		s.seq++
		d.Seq = s.seq
		s.queue = append(s.queue, d)
	}
	if len(s.queue) > maxQueued {
		s.queue = s.queue[len(s.queue)-maxQueued:]
	}
	s.mu.Unlock()
}

var frameIDPattern = regexp.MustCompile(`^[0-9]{1,20}$`)

func (s *Sensor) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /status", func(w http.ResponseWriter, r *http.Request) {
		s.mu.Lock()
		st := s.status
		s.mu.Unlock()
		writeJSON(w, st)
	})
	mux.HandleFunc("GET /detections", func(w http.ResponseWriter, r *http.Request) {
		after, e := strconv.ParseUint(r.URL.Query().Get("after"), 10, 64)
		if e != nil && r.URL.Query().Get("after") != "" {
			http.Error(w, "invalid cursor", http.StatusBadRequest)
			return
		}
		s.mu.Lock()
		out := []plate.Detection{}
		next := after
		for _, d := range s.queue {
			if d.Seq > after && len(out) < maxBatch {
				out = append(out, d)
				next = d.Seq
			}
		}
		instance, last := s.status.Instance, s.seq
		s.mu.Unlock()
		// last lets a reader notice that this process numbers detections from 1 again,
		// even when its saved cursor is beyond anything this process has produced.
		writeJSON(w, map[string]any{"instance": instance, "next": next, "last": last, "detections": out})
	})
	mux.HandleFunc("GET /frames/{id}", func(w http.ResponseWriter, r *http.Request) {
		id := r.PathValue("id")
		if !frameIDPattern.MatchString(id) {
			http.Error(w, "invalid frame", http.StatusBadRequest)
			return
		}
		f := s.acquireFrame(id)
		if f == nil {
			http.Error(w, "frame expired", http.StatusNotFound)
			return
		}
		b, e := EncodeJPEG(f.data, FrameWidth, FrameHeight, 85)
		s.releaseFrame(id, f)
		if e != nil {
			http.Error(w, "encode failed", http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "image/jpeg")
		w.Write(b)
	})
	return mux
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(v)
}

// Serve listens on the Unix socket (group-readable for the NCC server user).
func (s *Sensor) Serve(ctx context.Context) error {
	if e := os.MkdirAll(filepath.Dir(s.cfg.Socket), 0750); e != nil {
		return e
	}
	if e := os.Remove(s.cfg.Socket); e != nil && !errors.Is(e, os.ErrNotExist) {
		return e
	}
	l, e := net.Listen("unix", s.cfg.Socket)
	if e != nil {
		return e
	}
	if e = os.Chmod(s.cfg.Socket, 0660); e != nil {
		l.Close()
		return e
	}
	srv := &http.Server{Handler: s.Handler(), ReadHeaderTimeout: 5 * time.Second}
	go func() { <-ctx.Done(); srv.Close() }()
	if e = srv.Serve(l); errors.Is(e, http.ErrServerClosed) {
		return nil
	}
	return e
}
