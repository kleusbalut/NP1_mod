package adapters

import (
	"bytes"
	"context"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"

	"github.com/np1-control-center/ncc/internal/led"
)

func TestNotificationQuietsSavedPresetBeforePreparingWorker(t *testing.T) {
	store := led.NewScreenStore(filepath.Join(t.TempDir(), "frame.json"))
	order := []string{}
	h := &notificationLED{
		store: store,
		quiet: func() error { order = append(order, "quiet"); return nil },
		prepare: func() error {
			order = append(order, "prepare")
			if len(order) != 2 || order[0] != "quiet" {
				t.Fatal("worker preparation exposed the saved preset", order)
			}
			return nil
		},
	}
	mux := http.NewServeMux()
	registerNotificationLEDHandlers(mux, context.Background(), h)
	w := httptest.NewRecorder()
	r := httptest.NewRequest(http.MethodPost, "/led/notifications", bytes.NewBufferString(`{"settings":{"mode":"rainbow","brightness":180},"durationMs":1000}`))
	mux.ServeHTTP(w, r)
	if w.Code != http.StatusOK {
		t.Fatalf("status=%d body=%s", w.Code, w.Body.String())
	}
	h.mu.Lock()
	if h.cancel != nil {
		h.cancel()
	}
	h.mu.Unlock()
}

func TestNotificationPreparationFailureStaysQuiet(t *testing.T) {
	quiet := 0
	path := filepath.Join(t.TempDir(), "frame.json")
	h := &notificationLED{
		store: led.NewScreenStore(path),
		quiet: func() error { quiet++; return nil },
		prepare: func() error {
			return &led.ScreenError{Status: 503, Code: "LED_WORKER_NOT_CONFIRMED", Reason: "synthetic failure"}
		},
	}
	mux := http.NewServeMux()
	registerNotificationLEDHandlers(mux, context.Background(), h)
	w := httptest.NewRecorder()
	r := httptest.NewRequest(http.MethodPost, "/led/notifications", bytes.NewBufferString(`{"settings":{"mode":"rainbow","brightness":180},"durationMs":1000}`))
	mux.ServeHTTP(w, r)
	if w.Code != http.StatusServiceUnavailable || quiet != 1 {
		t.Fatalf("status=%d quiet=%d body=%s", w.Code, quiet, w.Body.String())
	}
	if _, active, e := led.ReadScreenFrame(path, time.Now()); e != nil || active {
		t.Fatalf("failed preparation created an active frame: active=%v err=%v", active, e)
	}
}

func TestNotificationTailAfterPlaybackAndReplacement(t *testing.T) {
	path := filepath.Join(t.TempDir(), "frame.json")
	h := &notificationLED{store: led.NewScreenStore(path)}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	n := led.Notification{Mode: "rainbow", Brightness: 180}
	_, e := h.start(ctx, n, 10*time.Second)
	if e != nil {
		t.Fatal(e)
	}
	// Starting the next queued announcement replaces the previous tail;
	// its canceled goroutine must never clear the new notification.
	id, e := h.start(ctx, n, 10*time.Second)
	if e != nil {
		t.Fatal(e)
	}
	time.Sleep(120 * time.Millisecond)
	h.mu.Lock()
	if h.id != id {
		t.Fatal("new notification ended prematurely")
	}
	h.tail <- struct{}{}
	h.mu.Unlock()
	time.Sleep(1500 * time.Millisecond)
	if _, active, e := led.ReadScreenFrame(path, time.Now()); e != nil || !active {
		t.Fatal("light ended before the two-second tail")
	}
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		_, active, e := led.ReadScreenFrame(path, time.Now())
		if e == nil && !active {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatal("notification did not restore the original LED state")
}
