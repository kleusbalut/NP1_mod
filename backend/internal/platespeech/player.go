package platespeech

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"os/exec"
	"strconv"
	"time"
)

// Pacat plays clip PCM on the device speaker through the Qualcomm continuous
// PCM offload path. Only the stream volume is set; the system sink volume is
// never changed.
type Pacat struct{ Path string }

const (
	playbackRate        = 48000
	playbackChannels    = 2
	playbackLatencyMS   = 400
	playbackProcessMS   = 40
	playbackBytesPerSec = playbackRate * playbackChannels * 2
)

func (p Pacat) Available() error {
	if _, e := exec.LookPath(p.Path); e != nil {
		return errors.New("本体の音声出力（PulseAudio）を利用できません")
	}
	return nil
}

func (p Pacat) Play(ctx context.Context, pcm []byte, volume int) error {
	if volume < 0 || volume > 100 {
		return errors.New("invalid volume")
	}
	pcm = nativePlaybackPCM(pcm)
	seconds := time.Duration(len(pcm)/playbackBytesPerSec+1) * time.Second
	ctx, cancel := context.WithTimeout(ctx, seconds+10*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, p.Path, pacatArguments(volume)...)
	cmd.Stdin = bytes.NewReader(pcm)
	cmd.WaitDelay = time.Second
	if out, e := cmd.CombinedOutput(); e != nil {
		if len(out) > 200 {
			out = out[:200]
		}
		return errors.New("本体スピーカーで再生できませんでした: " + string(bytes.TrimSpace(out)))
	}
	return nil
}

func pacatArguments(volume int) []string {
	return []string{"--playback", "--raw", "--server=unix:/run/pulse/native", "--device=offload0",
		"--client-name=NP1-Plate-Speech", "--stream-name=Plate-announcement", "--property=media.role=music",
		"--format=s16le", "--rate=" + strconv.Itoa(playbackRate), "--channels=" + strconv.Itoa(playbackChannels),
		"--latency-msec=" + strconv.Itoa(playbackLatencyMS), "--process-time-msec=" + strconv.Itoa(playbackProcessMS),
		"--volume=" + strconv.Itoa(volume*65536/100)}
}

// nativePlaybackPCM converts the VOICEVOX 24 kHz mono cache format to the
// NP1 Qualcomm sink's native 48 kHz stereo format before PulseAudio sees it.
// Linear 2x interpolation avoids the sink-side resampler that was observed to
// underrun repeatedly during a single word; the final sample is held once.
func nativePlaybackPCM(pcm []byte) []byte {
	pcm = pcm[:len(pcm)&^1]
	if len(pcm) == 0 {
		return nil
	}
	samples := len(pcm) / 2
	out := make([]byte, samples*8)
	for i := 0; i < samples; i++ {
		current := int16(binary.LittleEndian.Uint16(pcm[i*2:]))
		next := current
		if i+1 < samples {
			next = int16(binary.LittleEndian.Uint16(pcm[(i+1)*2:]))
		}
		middle := int16((int32(current) + int32(next)) / 2)
		at := i * 8
		binary.LittleEndian.PutUint16(out[at:], uint16(current))
		binary.LittleEndian.PutUint16(out[at+2:], uint16(current))
		binary.LittleEndian.PutUint16(out[at+4:], uint16(middle))
		binary.LittleEndian.PutUint16(out[at+6:], uint16(middle))
	}
	return out
}
