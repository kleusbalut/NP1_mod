package recordingmedia

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"image"
	"image/color"
	"image/jpeg"
	"io"
	"net/url"
	"strings"
	"testing"
)

func box(kind string, parts ...[]byte) []byte {
	body := bytes.Join(parts, nil)
	out := make([]byte, 8, 8+len(body))
	binary.BigEndian.PutUint32(out, uint32(8+len(body)))
	copy(out[4:], kind)
	return append(out, body...)
}
func u32(values ...uint32) []byte {
	out := make([]byte, 0, 4*len(values))
	for _, v := range values {
		out = binary.BigEndian.AppendUint32(out, v)
	}
	return out
}

// syntheticMP4 has 12 samples at 30 fps in two chunks; keyframes at samples 1 and 7.
func syntheticMP4(t *testing.T) ([]byte, [][]byte) {
	t.Helper()
	sps := []byte{0x67, 0x42, 0x00, 0x1f, 0xaa}
	pps := []byte{0x68, 0xce, 0x3c, 0x80}
	var samples [][]byte
	var mdat []byte
	for i := 0; i < 12; i++ {
		nal := append([]byte{0x41}, bytes.Repeat([]byte{byte(i + 1)}, 9+i)...)
		if i == 0 || i == 6 {
			nal[0] = 0x65
		}
		sample := append(u32(uint32(len(nal))), nal...)
		samples = append(samples, sample)
		mdat = append(mdat, sample...)
	}
	ftyp := box("ftyp", []byte("isom"), u32(0), []byte("isom"))
	mdatBox := box("mdat", mdat)
	dataStart := uint32(len(ftyp) + 8)
	avcC := box("avcC", []byte{1, 0x42, 0, 0x1f, 0xff, 0xe1}, []byte{0, byte(len(sps))}, sps, []byte{1, 0, byte(len(pps))}, pps)
	visual := make([]byte, 78)
	binary.BigEndian.PutUint16(visual[24:], 1920)
	binary.BigEndian.PutUint16(visual[26:], 1080)
	stsd := box("stsd", u32(0, 1), box("avc1", visual, avcC))
	var sizes []uint32
	for _, s := range samples {
		sizes = append(sizes, uint32(len(s)))
	}
	firstChunk := 0
	for _, s := range samples[:5] {
		firstChunk += len(s)
	}
	stbl := box("stbl", stsd,
		box("stts", u32(0, 1, 12, 1000)),
		box("stss", u32(0, 2, 1, 7)),
		box("stsc", u32(0, 2, 1, 5, 1, 2, 7, 1)),
		box("stsz", u32(0, 0, 12), u32(sizes...)),
		box("stco", u32(0, 2, dataStart, dataStart+uint32(firstChunk))))
	mdia := box("mdia", box("mdhd", u32(0, 0, 0, 30000, 12000, 0)), box("hdlr", u32(0, 0), []byte("vide"), u32(0, 0, 0), []byte{0}), box("minf", stbl))
	moov := box("moov", box("trak", mdia))
	return append(append(ftyp, mdatBox...), moov...), samples
}

func TestReadVideoTrack(t *testing.T) {
	file, samples := syntheticMP4(t)
	track, err := ReadVideoTrack(bytes.NewReader(file), int64(len(file)))
	if err != nil {
		t.Fatal(err)
	}
	if len(track.Samples) != 12 || track.Width != 1920 || track.Height != 1080 || track.NALLengthSize != 4 || track.Timescale != 30000 {
		t.Fatalf("%+v", track)
	}
	for i, s := range track.Samples {
		if got := file[s.Offset : s.Offset+int64(s.Size)]; !bytes.Equal(got, samples[i]) {
			t.Fatalf("sample %d offset mismatch", i)
		}
		if s.Key != (i == 0 || i == 6) {
			t.Fatalf("key flag %d", i)
		}
	}
	if d := track.Duration(); d < 0.39 || d > 0.41 {
		t.Fatalf("duration %v", d)
	}
	if n, d := track.FrameRate(); n != 30 || d != 1 {
		t.Fatalf("rate %d/%d", n, d)
	}
	if i, err := track.StartIndex(0.3); err != nil || i != 6 {
		t.Fatalf("seek %d %v", i, err)
	}
	if i, err := track.StartIndex(0.1); err != nil || i != 0 {
		t.Fatalf("seek %d %v", i, err)
	}
	if _, err := track.StartIndex(0.4); err == nil {
		t.Fatal("seek past the end accepted")
	}
	ps := track.ParameterSets()
	if !bytes.HasPrefix(ps, []byte{0, 0, 0, 1, 0x67}) || !bytes.Contains(ps, []byte{0, 0, 0, 1, 0x68}) {
		t.Fatalf("% x", ps)
	}
	annex, err := track.AnnexB(nil, samples[0])
	if err != nil || !bytes.HasPrefix(annex, []byte{0, 0, 0, 1, 0x65}) || len(annex) != len(samples[0]) {
		t.Fatalf("% x %v", annex, err)
	}
	if _, err := track.AnnexB(nil, []byte{0, 0, 1, 0, 1}); err == nil {
		t.Fatal("overlong NAL accepted")
	}
}

func TestReadVideoTrackRejectsDamage(t *testing.T) {
	file, _ := syntheticMP4(t)
	if _, err := ReadVideoTrack(bytes.NewReader(file[:len(file)-30]), int64(len(file)-30)); err == nil {
		t.Fatal("truncated moov accepted")
	}
	bad := append([]byte(nil), file...)
	bad = bytes.Replace(bad, []byte("vide"), []byte("soun"), 1)
	if _, err := ReadVideoTrack(bytes.NewReader(bad), int64(len(bad))); err == nil {
		t.Fatal("non-video track accepted")
	}
	// The data is declared beyond the end of the file.
	short := append([]byte(nil), file...)
	idx := bytes.Index(short, []byte("stco"))
	binary.BigEndian.PutUint32(short[idx+12:], 0xFFFFFFF0)
	if _, err := ReadVideoTrack(bytes.NewReader(short), int64(len(short))); err == nil {
		t.Fatal("out-of-file chunk accepted")
	}
}

func TestParseMJPEGQuery(t *testing.T) {
	o, err := ParseMJPEGQuery(url.Values{})
	if err != nil || o.Width != 640 || o.FPS != 10 || o.Quality != 60 || o.Start != 0 || o.Height() != 360 {
		t.Fatalf("%+v %v", o, err)
	}
	o, err = ParseMJPEGQuery(url.Values{"t": {"90"}, "w": {"1280"}, "fps": {"15"}, "q": {"85"}})
	if err != nil || o.Start != 90 || o.Height() != 720 {
		t.Fatalf("%+v %v", o, err)
	}
	for _, q := range []string{"w=800", "fps=0", "fps=16", "q=29", "q=86", "t=86401", "t=-1", "t=", "t=1.5", "t=1&t=2", "x=1", "fps=1e1", "t=+5"} {
		v, _ := url.ParseQuery(q)
		if _, err := ParseMJPEGQuery(v); err == nil {
			t.Errorf("%s accepted", q)
		}
	}
}

func TestGStreamerArgsHaveNoShellSyntax(t *testing.T) {
	args := MJPEGOptions{Width: 1280, FPS: 15, Quality: 85}.GStreamerArgs(1920, 1080, 30000, 1001)
	joined := strings.Join(args, " ")
	for _, want := range []string{"width=1920,height=1080,framerate=30000/1001", "framerate=15/1", "width=1280,height=720", "quality=85", "fdsink fd=1 sync=false"} {
		if !strings.Contains(joined, want) {
			t.Errorf("missing %s in %s", want, joined)
		}
	}
	for _, a := range args {
		if strings.ContainsAny(a, ";&|$`\n") {
			t.Errorf("shell syntax in %q", a)
		}
	}
}

func testJPEG(t *testing.T, w, h int) []byte {
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			img.Set(x, y, color.RGBA{uint8(x * 7), uint8(y * 11), uint8(x ^ y), 255})
		}
	}
	var b bytes.Buffer
	if err := jpeg.Encode(&b, img, &jpeg.Options{Quality: 70}); err != nil {
		t.Fatal(err)
	}
	return b.Bytes()
}

// chunkReader returns a few bytes at a time to cross every boundary.
type chunkReader struct {
	data []byte
	n    int
}

func (c *chunkReader) Read(p []byte) (int, error) {
	if len(c.data) == 0 {
		return 0, io.EOF
	}
	n := c.n
	if n > len(c.data) {
		n = len(c.data)
	}
	if n > len(p) {
		n = len(p)
	}
	copy(p, c.data[:n])
	c.data = c.data[n:]
	return n, nil
}

func TestReadJPEGSplitsConcatenation(t *testing.T) {
	frames := [][]byte{testJPEG(t, 33, 17), testJPEG(t, 64, 64), testJPEG(t, 8, 8)}
	stream := bytes.Join(frames, nil)
	for _, chunk := range []int{1, 3, 7, 4096} {
		r := bufio.NewReaderSize(&chunkReader{append([]byte(nil), stream...), chunk}, 16)
		for i, want := range frames {
			got, err := ReadJPEG(r)
			if err != nil || !bytes.Equal(got, want) {
				t.Fatalf("chunk %d frame %d: %v", chunk, i, err)
			}
			if _, err := jpeg.Decode(bytes.NewReader(got)); err != nil {
				t.Fatal(err)
			}
		}
		if _, err := ReadJPEG(r); err != io.EOF {
			t.Fatalf("chunk %d end: %v", chunk, err)
		}
	}
}

func TestReadJPEGRejectsGarbageAndTruncation(t *testing.T) {
	if _, err := ReadJPEG(bufio.NewReader(strings.NewReader("hello"))); err != ErrBadJPEG {
		t.Fatal(err)
	}
	frame := testJPEG(t, 32, 32)
	if _, err := ReadJPEG(bufio.NewReader(bytes.NewReader(frame[:len(frame)-5]))); err != io.ErrUnexpectedEOF {
		t.Fatal(err)
	}
}
