package broker

import (
	"errors"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"time"

	"github.com/np1-control-center/ncc/internal/adapters"
)

// ServeMJPEG runs the recording converter as its own service. It serves one
// read-only route on a private socket for the web process and holds no other
// authority: it opens finalized recordings read-only and starts only the
// fixed GStreamer pipeline. Keeping it out of the broker lets systemd apply a
// separate CPU and memory budget, so conversion cannot starve the broker.
func ServeMJPEG(socket string, uid uint32) error {
	if e := os.MkdirAll(filepath.Dir(socket), 0750); e != nil {
		return e
	}
	if st, e := os.Lstat(socket); e == nil {
		if st.Mode()&os.ModeSocket == 0 {
			return errors.New("socket path occupied")
		}
		if e = os.Remove(socket); e != nil {
			return e
		}
	}
	l, e := net.Listen("unix", socket)
	if e != nil {
		return e
	}
	defer l.Close()
	if e = os.Chmod(socket, 0600); e != nil {
		return e
	}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /recordings/{id}/mjpeg", adapters.HandleRecordingMJPEG)
	s := &http.Server{Handler: mux, ReadHeaderTimeout: 5 * time.Second, IdleTimeout: 20 * time.Second, MaxHeaderBytes: 8192}
	return s.Serve(listener{l, uid})
}
