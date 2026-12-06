package recordingmedia

import (
	"bufio"
	"errors"
	"fmt"
	"io"
	"net/url"
	"strconv"
)

// MJPEGOptions describes a converted recording stream for small clients that
// cannot decode H.264 (for example the in-vehicle Tab5 viewer).
type MJPEGOptions struct {
	Start   float64 // seconds; decoding begins at the keyframe at or before it
	Width   int     // 640 or 1280, height follows at 16:9
	FPS     int     // 1..15
	Quality int     // JPEG quality 30..85
}

const (
	MJPEGDefaultWidth   = 640
	MJPEGDefaultFPS     = 10
	MJPEGDefaultQuality = 60
	MJPEGMaxStart       = 86400
)

func (o MJPEGOptions) Height() int { return o.Width * 9 / 16 }

// StrictInt reads one decimal query value; empty, signed, repeated or out-of-range input is an error.
func StrictInt(values url.Values, key string, def, min, max int) (int, error) {
	list, present := values[key]
	if !present {
		return def, nil
	}
	if len(list) != 1 || len(list[0]) == 0 || len(list[0]) > 9 {
		return 0, fmt.Errorf("invalid %s", key)
	}
	for _, c := range list[0] {
		if c < '0' || c > '9' {
			return 0, fmt.Errorf("invalid %s", key)
		}
	}
	n, err := strconv.Atoi(list[0])
	if err != nil || n < min || n > max {
		return 0, fmt.Errorf("invalid %s", key)
	}
	return n, nil
}

// ParseMJPEGQuery accepts t, w, fps and q. Unknown, duplicated, empty or
// out-of-range values are rejected instead of being clamped.
func ParseMJPEGQuery(values url.Values) (MJPEGOptions, error) {
	for key := range values {
		switch key {
		case "t", "w", "fps", "q":
		default:
			return MJPEGOptions{}, errors.New("unknown parameter")
		}
	}
	start, err := StrictInt(values, "t", 0, 0, MJPEGMaxStart)
	if err != nil {
		return MJPEGOptions{}, err
	}
	width, err := StrictInt(values, "w", MJPEGDefaultWidth, 640, 1280)
	if err != nil || (width != 640 && width != 1280) {
		return MJPEGOptions{}, errors.New("invalid w")
	}
	fps, err := StrictInt(values, "fps", MJPEGDefaultFPS, 1, 15)
	if err != nil {
		return MJPEGOptions{}, err
	}
	quality, err := StrictInt(values, "q", MJPEGDefaultQuality, 30, 85)
	if err != nil {
		return MJPEGOptions{}, err
	}
	return MJPEGOptions{Start: float64(start), Width: width, FPS: fps, Quality: quality}, nil
}

// GStreamerArgs builds the conversion pipeline. Only validated integers are
// interpolated and no shell is involved. Raw Annex B arrives on stdin and one
// continuous JPEG stream leaves on stdout.
func (o MJPEGOptions) GStreamerArgs(srcWidth, srcHeight, rateNum, rateDen int) []string {
	return []string{
		"-q",
		"fdsrc", "fd=0", "blocksize=262144", "!",
		fmt.Sprintf("video/x-h264,stream-format=byte-stream,width=%d,height=%d,framerate=%d/%d", srcWidth, srcHeight, rateNum, rateDen), "!",
		"h264parse", "!",
		"avdec_h264", "!",
		"videorate", "drop-only=true", "!",
		fmt.Sprintf("video/x-raw,framerate=%d/1", o.FPS), "!",
		"videoscale", "!",
		fmt.Sprintf("video/x-raw,width=%d,height=%d", o.Width, o.Height()), "!",
		"videoconvert", "!",
		"video/x-raw,format=I420", "!",
		"jpegenc", fmt.Sprintf("quality=%d", o.Quality), "!",
		"fdsink", "fd=1", "sync=false",
	}
}

// MaxJPEGBytes bounds one frame read back from the converter.
const MaxJPEGBytes = 4 << 20

var ErrBadJPEG = errors.New("invalid JPEG stream")

// ReadJPEG returns the next complete JPEG (SOI through EOI). It walks marker
// segments, so FFD9 bytes inside headers or stuffed entropy data cannot end a
// frame early. io.EOF is returned only between frames.
func ReadJPEG(r *bufio.Reader) ([]byte, error) {
	b0, err := r.ReadByte()
	if err != nil {
		return nil, err
	}
	b1, err := r.ReadByte()
	if err != nil {
		return nil, unexpected(err)
	}
	if b0 != 0xFF || b1 != 0xD8 {
		return nil, ErrBadJPEG
	}
	out := []byte{0xFF, 0xD8}
	pending := -1 // marker already consumed while scanning entropy data
	for {
		var marker byte
		if pending >= 0 {
			marker, pending = byte(pending), -1
		} else {
			marker, err = readMarker(r, &out)
			if err != nil {
				return nil, err
			}
		}
		switch {
		case marker == 0xD9:
			return out, nil
		case marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7):
			continue
		}
		var l [2]byte
		if _, err := io.ReadFull(r, l[:]); err != nil {
			return nil, unexpected(err)
		}
		n := int(l[0])<<8 | int(l[1])
		if n < 2 || len(out)+n > MaxJPEGBytes {
			return nil, ErrBadJPEG
		}
		out = append(out, l[0], l[1])
		start := len(out)
		out = append(out, make([]byte, n-2)...)
		if _, err := io.ReadFull(r, out[start:]); err != nil {
			return nil, unexpected(err)
		}
		if marker != 0xDA {
			continue
		}
		// Entropy-coded data runs to the next real marker.
		for pending < 0 {
			c, err := r.ReadByte()
			if err != nil {
				return nil, unexpected(err)
			}
			if len(out) >= MaxJPEGBytes {
				return nil, ErrBadJPEG
			}
			out = append(out, c)
			if c != 0xFF {
				continue
			}
			d, err := r.ReadByte()
			if err != nil {
				return nil, unexpected(err)
			}
			out = append(out, d)
			if d == 0x00 || (d >= 0xD0 && d <= 0xD7) || d == 0xFF {
				continue
			}
			pending = int(d)
		}
	}
}

func readMarker(r *bufio.Reader, out *[]byte) (byte, error) {
	for {
		c, err := r.ReadByte()
		if err != nil {
			return 0, unexpected(err)
		}
		if c != 0xFF {
			return 0, ErrBadJPEG
		}
		d, err := r.ReadByte()
		if err != nil {
			return 0, unexpected(err)
		}
		if d == 0xFF {
			continue
		}
		if d == 0x00 {
			return 0, ErrBadJPEG
		}
		*out = append(*out, 0xFF, d)
		return d, nil
	}
}

func unexpected(err error) error {
	if err == io.EOF {
		return io.ErrUnexpectedEOF
	}
	return err
}
