package api

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"

	"github.com/np1-control-center/ncc/internal/config"
	"github.com/np1-control-center/ncc/internal/plate"
)

// The random installation identity is independent of hostname, IP and hardware serial.
func (p *plateService) mobileReceiver() (string, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	path := filepath.Join(p.dir, "mobile-receiver.json")
	data, e := os.ReadFile(path)
	var id string
	if e == nil {
		if json.Unmarshal(data, &id) != nil || len(id) != 32 {
			return "", errors.New("invalid receiver identity")
		}
		_, e = hex.DecodeString(id)
		return id, e
	}
	if !errors.Is(e, os.ErrNotExist) {
		return "", e
	}
	var b [16]byte
	if _, e = rand.Read(b[:]); e != nil {
		return "", e
	}
	id = hex.EncodeToString(b[:])
	return id, config.Atomic(path, id)
}

func (s *Server) registerMobilePlate() {
	p := s.plates
	s.mux.HandleFunc("GET /api/v1/plate/mobile/receiver", func(w http.ResponseWriter, r *http.Request) {
		id, e := p.mobileReceiver()
		if e != nil {
			fail(w, 503, "STORAGE_UNAVAILABLE", "受信機の識別子を読み込めません")
			return
		}
		jsonOut(w, 200, map[string]string{"receiver": id})
	})
	s.mux.HandleFunc("POST /api/v1/plate/mobile/records", func(w http.ResponseWriter, r *http.Request) {
		id, e := p.mobileReceiver()
		if e != nil {
			fail(w, 503, "STORAGE_UNAVAILABLE", "受信機の識別子を読み込めません")
			return
		}
		if r.Header.Get("X-NP1-Receiver") != id {
			fail(w, 409, "RECEIVER_MISMATCH", "送信先のNP1が異なります")
			return
		}
		var m plate.MobileObservation
		dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 3<<20))
		dec.DisallowUnknownFields()
		if dec.Decode(&m) != nil || dec.Decode(&struct{}{}) != io.EOF || m.Receiver != id {
			fail(w, 400, "INVALID_INPUT", "認識データを確認してください")
			return
		}
		record, e := p.store.ImportMobile(m, p.currentSettings())
		if errors.Is(e, plate.ErrMobileInput) {
			fail(w, 400, "INVALID_INPUT", e.Error())
			return
		}
		if e != nil {
			fail(w, 503, "STORAGE_UNAVAILABLE", "画像または履歴を保存できません")
			return
		}
		jsonOut(w, 200, map[string]string{"id": record.ID})
	})
}
