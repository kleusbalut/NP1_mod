package recordingmedia

import (
	"encoding/binary"
	"errors"
	"io"
	"math"
)

// Video sample tables are read from a finalized recording so that a viewer can
// start decoding at a keyframe without scanning the whole file. Everything is
// bounded: box counts, table sizes and sample counts.

const (
	maxVideoSamples = 1 << 20
	maxSampleBytes  = 8 << 20
)

type VideoSample struct {
	Offset int64
	Size   uint32
	DTS    int64 // media timescale units
	Key    bool
}

type VideoTrack struct {
	Timescale     uint32
	NALLengthSize int
	Width, Height int
	Samples       []VideoSample
	sps, pps      [][]byte
}

var errVideoTrack = errors.New("unsupported video sample table")

func be32At(b []byte, i int) uint32 { return binary.BigEndian.Uint32(b[i : i+4]) }

type tableReader struct {
	r io.ReaderAt
}

// fullTable returns the payload of a full box after the version/flags word.
func (t tableReader) fullTable(b mp4Box, min, max int) ([]byte, error) {
	n := b.end - b.payload
	if n < int64(min) || n > int64(max) {
		return nil, errVideoTrack
	}
	data, err := readMP4Bytes(t.r, b, int(n))
	if err != nil {
		return nil, err
	}
	return data, nil
}

func childBoxes(r io.ReaderAt, parent mp4Box, budget *int) (map[string]mp4Box, error) {
	out := map[string]mp4Box{}
	for off := parent.payload; off < parent.end; {
		*budget--
		if *budget < 0 {
			return nil, errors.New("MP4 box count limit")
		}
		b, err := readMP4Box(r, off, parent.end)
		if err != nil {
			return nil, err
		}
		off = b.end
		if _, dup := out[b.kind]; !dup {
			out[b.kind] = b
		}
	}
	return out, nil
}

// ReadVideoTrack parses the first H.264 video track of a finalized MP4.
func ReadVideoTrack(r io.ReaderAt, size int64) (*VideoTrack, error) {
	budget := 4096
	var moov mp4Box
	found := false
	for off := int64(0); off < size; {
		budget--
		if budget < 0 {
			return nil, errors.New("MP4 box count limit")
		}
		b, err := readMP4Box(r, off, size)
		if err != nil {
			return nil, err
		}
		off = b.end
		if b.kind == "moov" {
			moov, found = b, true
			break
		}
	}
	if !found {
		return nil, errors.New("recording not finalized")
	}
	for off := moov.payload; off < moov.end; {
		budget--
		if budget < 0 {
			return nil, errors.New("MP4 box count limit")
		}
		b, err := readMP4Box(r, off, moov.end)
		if err != nil {
			return nil, err
		}
		off = b.end
		if b.kind != "trak" {
			continue
		}
		track, err := readTrak(r, b, size, &budget)
		if err == nil {
			return track, nil
		}
		if err != errVideoTrack {
			return nil, err
		}
	}
	return nil, errVideoTrack
}

func readTrak(r io.ReaderAt, trak mp4Box, fileSize int64, budget *int) (*VideoTrack, error) {
	t := tableReader{r}
	kids, err := childBoxes(r, trak, budget)
	if err != nil {
		return nil, err
	}
	mdia, ok := kids["mdia"]
	if !ok {
		return nil, errVideoTrack
	}
	mk, err := childBoxes(r, mdia, budget)
	if err != nil {
		return nil, err
	}
	hdlr, ok1 := mk["hdlr"]
	mdhd, ok2 := mk["mdhd"]
	minf, ok3 := mk["minf"]
	if !ok1 || !ok2 || !ok3 {
		return nil, errVideoTrack
	}
	h, err := readMP4Bytes(r, hdlr, 12)
	if err != nil || string(h[8:12]) != "vide" {
		return nil, errVideoTrack
	}
	md, err := t.fullTable(mdhd, 24, 64)
	if err != nil {
		return nil, errVideoTrack
	}
	var timescale uint32
	if md[0] == 1 {
		if len(md) < 24 {
			return nil, errVideoTrack
		}
		timescale = be32At(md, 20)
	} else {
		timescale = be32At(md, 12)
	}
	if timescale == 0 {
		return nil, errVideoTrack
	}
	mf, err := childBoxes(r, minf, budget)
	if err != nil {
		return nil, err
	}
	stbl, ok := mf["stbl"]
	if !ok {
		return nil, errVideoTrack
	}
	sk, err := childBoxes(r, stbl, budget)
	if err != nil {
		return nil, err
	}
	for _, name := range []string{"stsd", "stts", "stsz", "stsc"} {
		if _, ok := sk[name]; !ok {
			return nil, errVideoTrack
		}
	}
	co, hasCO := sk["stco"]
	wide := false
	if !hasCO {
		if co, hasCO = sk["co64"]; !hasCO {
			return nil, errVideoTrack
		}
		wide = true
	}
	track := &VideoTrack{Timescale: timescale}
	if err := track.readSampleEntry(r, sk["stsd"]); err != nil {
		return nil, err
	}
	// stsz
	szData, err := t.fullTable(sk["stsz"], 12, 4+4+4+4*maxVideoSamples)
	if err != nil {
		return nil, err
	}
	fixed, count := be32At(szData, 4), be32At(szData, 8)
	if count == 0 || count > maxVideoSamples || (fixed == 0 && len(szData) < 12+4*int(count)) {
		return nil, errVideoTrack
	}
	sizes := make([]uint32, count)
	for i := range sizes {
		if fixed != 0 {
			sizes[i] = fixed
		} else {
			sizes[i] = be32At(szData, 12+4*i)
		}
		if sizes[i] == 0 || sizes[i] > maxSampleBytes {
			return nil, errVideoTrack
		}
	}
	// stts -> DTS
	sttsData, err := t.fullTable(sk["stts"], 8, 8+8*65536)
	if err != nil {
		return nil, err
	}
	entries := int(be32At(sttsData, 4))
	if entries < 1 || len(sttsData) < 8+8*entries {
		return nil, errVideoTrack
	}
	dts := make([]int64, 0, count)
	var clock int64
	for i := 0; i < entries && len(dts) < int(count); i++ {
		n, delta := be32At(sttsData, 8+8*i), be32At(sttsData, 12+8*i)
		for j := uint32(0); j < n && len(dts) < int(count); j++ {
			dts = append(dts, clock)
			clock += int64(delta)
		}
	}
	if len(dts) != int(count) {
		return nil, errVideoTrack
	}
	// stss -> keyframes (absent means every sample is a sync sample)
	keys := make([]bool, count)
	if stss, ok := sk["stss"]; ok {
		d, err := t.fullTable(stss, 8, 8+4*maxVideoSamples)
		if err != nil {
			return nil, err
		}
		n := int(be32At(d, 4))
		if n < 0 || len(d) < 8+4*n {
			return nil, errVideoTrack
		}
		for i := 0; i < n; i++ {
			s := be32At(d, 8+4*i)
			if s >= 1 && s <= count {
				keys[s-1] = true
			}
		}
	} else {
		for i := range keys {
			keys[i] = true
		}
	}
	// stsc + chunk offsets
	scData, err := t.fullTable(sk["stsc"], 8, 8+12*65536)
	if err != nil {
		return nil, err
	}
	scN := int(be32At(scData, 4))
	if scN < 1 || len(scData) < 8+12*scN {
		return nil, errVideoTrack
	}
	coData, err := t.fullTable(co, 8, 8+8*maxVideoSamples)
	if err != nil {
		return nil, err
	}
	chunks := int(be32At(coData, 4))
	width := 4
	if wide {
		width = 8
	}
	if chunks < 1 || len(coData) < 8+width*chunks {
		return nil, errVideoTrack
	}
	track.Samples = make([]VideoSample, 0, count)
	next := 0
	for c := 0; c < chunks && next < int(count); c++ {
		per := uint32(0)
		for e := 0; e < scN; e++ {
			if be32At(scData, 8+12*e) <= uint32(c+1) {
				per = be32At(scData, 12+12*e)
			}
		}
		if per == 0 {
			return nil, errVideoTrack
		}
		var offset int64
		if wide {
			v := binary.BigEndian.Uint64(coData[8+8*c:])
			if v > math.MaxInt64 {
				return nil, errVideoTrack
			}
			offset = int64(v)
		} else {
			offset = int64(be32At(coData, 8+4*c))
		}
		for j := uint32(0); j < per && next < int(count); j++ {
			end := offset + int64(sizes[next])
			if offset < 0 || end > fileSize {
				return nil, errVideoTrack
			}
			track.Samples = append(track.Samples, VideoSample{Offset: offset, Size: sizes[next], DTS: dts[next], Key: keys[next]})
			offset = end
			next++
		}
	}
	if next != int(count) || !track.Samples[0].Key {
		return nil, errVideoTrack
	}
	return track, nil
}

func (v *VideoTrack) readSampleEntry(r io.ReaderAt, stsd mp4Box) error {
	// version/flags(4) entry_count(4), then the first sample entry box.
	if stsd.end-stsd.payload < 8+8+78 {
		return errVideoTrack
	}
	entry, err := readMP4Box(r, stsd.payload+8, stsd.end)
	if err != nil || (entry.kind != "avc1" && entry.kind != "avc3") {
		return errVideoTrack
	}
	head, err := readMP4Bytes(r, mp4Box{payload: entry.payload, end: entry.end}, 78)
	if err != nil {
		return errVideoTrack
	}
	v.Width = int(binary.BigEndian.Uint16(head[24:26]))
	v.Height = int(binary.BigEndian.Uint16(head[26:28]))
	for off, n := entry.payload+78, 0; off < entry.end && n < 32; n++ {
		b, err := readMP4Box(r, off, entry.end)
		if err != nil {
			return errVideoTrack
		}
		off = b.end
		if b.kind != "avcC" {
			continue
		}
		length := b.end - b.payload
		if length < 7 || length > 65536 {
			return errVideoTrack
		}
		data, err := readMP4Bytes(r, b, int(length))
		if err != nil || data[0] != 1 {
			return errVideoTrack
		}
		v.NALLengthSize = int(data[4]&3) + 1
		if v.NALLengthSize == 3 {
			return errVideoTrack
		}
		pos := 6
		read := func(count int) ([][]byte, bool) {
			var sets [][]byte
			for i := 0; i < count; i++ {
				if pos+2 > len(data) {
					return nil, false
				}
				l := int(binary.BigEndian.Uint16(data[pos:]))
				pos += 2
				if l < 1 || pos+l > len(data) {
					return nil, false
				}
				sets = append(sets, data[pos:pos+l])
				pos += l
			}
			return sets, true
		}
		var ok bool
		if v.sps, ok = read(int(data[5] & 31)); !ok || len(v.sps) == 0 || pos >= len(data) {
			return errVideoTrack
		}
		count := int(data[pos])
		pos++
		if v.pps, ok = read(count); !ok || len(v.pps) == 0 {
			return errVideoTrack
		}
		return nil
	}
	return errVideoTrack
}

// Duration in seconds, from the last sample's DTS plus the average step.
func (v *VideoTrack) Duration() float64 {
	n := len(v.Samples)
	if n == 0 {
		return 0
	}
	step := int64(0)
	if n > 1 {
		step = v.Samples[n-1].DTS / int64(n-1)
	}
	return float64(v.Samples[n-1].DTS+step) / float64(v.Timescale)
}

// FrameRate returns an integer-ratio frame rate for decoder caps.
func (v *VideoTrack) FrameRate() (num, den int) {
	n := len(v.Samples)
	if n < 2 || v.Samples[n-1].DTS <= 0 {
		return 30, 1
	}
	fps := float64(n-1) * float64(v.Timescale) / float64(v.Samples[n-1].DTS)
	switch {
	case fps < 1 || fps > 120:
		return 30, 1
	case math.Abs(fps-math.Round(fps)) < 0.02:
		return int(math.Round(fps)), 1
	case math.Abs(fps*1001/1000-math.Round(fps*1001/1000)) < 0.05:
		return int(math.Round(fps*1001/1000)) * 1000, 1001
	}
	return int(math.Round(fps * 1000)), 1000
}

// StartIndex returns the keyframe at or before the requested second.
func (v *VideoTrack) StartIndex(seconds float64) (int, error) {
	if seconds < 0 || seconds >= v.Duration() {
		return 0, errors.New("start beyond recording")
	}
	target := int64(seconds * float64(v.Timescale))
	best := 0
	for i, s := range v.Samples {
		if s.DTS > target {
			break
		}
		if s.Key {
			best = i
		}
	}
	return best, nil
}

var annexStartCode = []byte{0, 0, 0, 1}

// ParameterSets returns SPS and PPS in Annex B form.
func (v *VideoTrack) ParameterSets() []byte {
	var out []byte
	for _, set := range v.sps {
		out = append(append(out, annexStartCode...), set...)
	}
	for _, set := range v.pps {
		out = append(append(out, annexStartCode...), set...)
	}
	return out
}

// AnnexB converts one length-prefixed sample to start-code form, appended to dst.
func (v *VideoTrack) AnnexB(dst, sample []byte) ([]byte, error) {
	n := v.NALLengthSize
	for len(sample) > 0 {
		if len(sample) < n {
			return dst, errors.New("truncated NAL length")
		}
		l := 0
		for _, b := range sample[:n] {
			l = l<<8 | int(b)
		}
		sample = sample[n:]
		if l < 1 || l > len(sample) {
			return dst, errors.New("invalid NAL length")
		}
		dst = append(append(dst, annexStartCode...), sample[:l]...)
		sample = sample[l:]
	}
	return dst, nil
}
