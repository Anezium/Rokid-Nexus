package whatsappengine

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"sync"
	"time"

	"github.com/purpshell/meowcaller"
)

const (
	callOfferTimeout = 12 * time.Second
	callRingTimeout  = 45 * time.Second
	audioFrameBytes  = meowcaller.FrameSamples * 2
)

// OutgoingCall is owned by both the connected session and the screen that dialed.
// Closing either side stops local media immediately, including while dialing.
type OutgoingCall struct {
	videoMu sync.Mutex
	video   *videoAttempt
	ctx     context.Context
	cancel  context.CancelFunc
	mu      sync.Mutex
	call    *meowcaller.Call
	failure string
	done    chan struct{}
	mic     chan []float32
	speaker chan []byte
}

func (w *WhatsApp) StartCall(recipient string) (*OutgoingCall, error) {
	if !validRecipient(recipient) {
		return nil, errors.New("a direct WhatsApp conversation is required")
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.ctx.Err() != nil || w.account == "" || w.blocker != "" || !w.conn.IsConnected() || !w.conn.IsLoggedIn() {
		return nil, errors.New("WhatsApp is not connected")
	}
	if active := w.outgoingCall; active != nil {
		select {
		case <-active.done:
		default:
			return nil, errors.New("a call is already open")
		}
	}
	if w.callClient == nil {
		return nil, errors.New("calling unavailable")
	}
	ctx, cancel := context.WithCancel(w.ctx)
	call := &OutgoingCall{
		ctx: ctx, cancel: cancel, done: make(chan struct{}),
		mic: make(chan []float32, 3), speaker: make(chan []byte, 3),
	}
	w.outgoingCall = call
	go call.run(w.callClient, recipient)
	return call, nil
}

func (c *OutgoingCall) run(client *meowcaller.Client, recipient string) {
	defer close(c.done)
	defer c.cancel()
	if c.ctx.Err() != nil {
		return
	}
	offerCtx, cancelOffer := context.WithTimeout(c.ctx, callOfferTimeout)
	raw, err := client.Call(offerCtx, recipient)
	cancelOffer()
	if err != nil {
		c.fail("failed")
		return
	}
	defer func() {
		if raw.State() != meowcaller.CallPhaseEnded {
			_ = raw.Hangup()
		}
	}()
	if c.ctx.Err() != nil {
		return
	}
	raw.Play(callMic{call: c})
	raw.Receive(meowcaller.SinkFunc(c.queueSpeaker))
	c.mu.Lock()
	c.call = raw
	c.mu.Unlock()

	ring := time.NewTimer(callRingTimeout)
	defer ring.Stop()
	tick := time.NewTicker(120 * time.Millisecond)
	defer tick.Stop()
	ringDeadline := ring.C
	for {
		switch raw.State() {
		case meowcaller.CallPhaseEnded:
			return
		case meowcaller.CallPhaseActive:
			ring.Stop()
			ringDeadline = nil
		}
		select {
		case <-c.ctx.Done():
			return
		case <-ringDeadline:
			if raw.State() != meowcaller.CallPhaseActive {
				c.fail("no_answer")
				return
			}
			ringDeadline = nil
		case <-tick.C:
		}
	}
}

func (c *OutgoingCall) fail(state string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.ctx.Err() == nil {
		c.failure = state
	}
}

func (c *OutgoingCall) State() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.failure != "" {
		return c.failure
	}
	if c.ctx.Err() != nil {
		return "ended"
	}
	if c.call == nil {
		return "dialing"
	}
	switch c.call.State() {
	case meowcaller.CallPhaseRinging:
		return "ringing"
	case meowcaller.CallPhaseConnecting:
		return "connecting"
	case meowcaller.CallPhaseActive:
		return "active"
	case meowcaller.CallPhaseEnded:
		return "ended"
	default:
		return "dialing"
	}
}

func (c *OutgoingCall) Hangup() { c.cancel() }

func (c *OutgoingCall) PushAudio(pcm []byte) {
	if len(pcm) != audioFrameBytes || c.State() != "active" {
		return
	}
	frame := make([]float32, meowcaller.FrameSamples)
	for i := range frame {
		frame[i] = float32(int16(binary.LittleEndian.Uint16(pcm[2*i:]))) / 32768
	}
	enqueueLatest(c.mic, frame)
}

func (c *OutgoingCall) PullAudio() []byte {
	if c.State() != "active" {
		return nil
	}
	timeout := time.NewTimer(120 * time.Millisecond)
	defer timeout.Stop()
	select {
	case frame := <-c.speaker:
		if c.ctx.Err() == nil {
			return frame
		}
	case <-timeout.C:
	case <-c.ctx.Done():
	}
	return nil
}

func (c *OutgoingCall) queueSpeaker(frame []float32) {
	if c.ctx.Err() != nil || len(frame) == 0 || len(frame) > 4*meowcaller.FrameSamples {
		return
	}
	pcm := make([]byte, len(frame)*2)
	for i, sample := range frame {
		sample = min(max(sample, -1), 32767.0/32768.0)
		binary.LittleEndian.PutUint16(pcm[2*i:], uint16(int16(sample*32768)))
	}
	enqueueLatest(c.speaker, pcm)
}

// A stalled audio device cannot block Go's media loop or build a latency backlog.
func enqueueLatest[T any](queue chan T, frame T) {
	select {
	case queue <- frame:
		return
	default:
	}
	select {
	case <-queue:
	default:
	}
	select {
	case queue <- frame:
	default:
	}
}

type callMic struct{ call *OutgoingCall }

func (m callMic) ReadFrame() ([]float32, error) {
	if m.call.ctx.Err() != nil {
		return nil, io.EOF
	}
	select {
	case frame := <-m.call.mic:
		return frame, nil
	default:
		return nil, nil
	}
}

func (m callMic) Close() error { return nil }
