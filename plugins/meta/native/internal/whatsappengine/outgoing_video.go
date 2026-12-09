package whatsappengine

import (
	"errors"
	"sync/atomic"
	"time"

	"github.com/purpshell/meowcaller"
	"github.com/purpshell/meowcaller/signaling"
)

const (
	videoPending int32 = iota
	videoAccepted
	videoRefused
)

type videoAttempt struct {
	state    atomic.Int32
	rotation int // under OutgoingCall.videoMu
}

func (c *OutgoingCall) activeCall() *meowcaller.Call {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.ctx.Err() == nil && c.call != nil && c.call.State() == meowcaller.CallPhaseActive {
		return c.call
	}
	return nil
}

func (c *OutgoingCall) StartVideo() error {
	c.videoMu.Lock()
	defer c.videoMu.Unlock()
	call := c.activeCall()
	if call == nil || c.video != nil {
		return errors.New("camera upgrade unavailable")
	}
	attempt := &videoAttempt{rotation: -1}
	// Leave orientation and frame sends gated until the accepting peer responds.
	call.OnVideoState(func(state meowcaller.VideoState) {
		switch state.Raw {
		case signaling.VideoStateUpgradeAccept, signaling.VideoStateEnabled:
			attempt.state.CompareAndSwap(videoPending, videoAccepted)
		case signaling.VideoStateUpgradeReject, signaling.VideoStateUpgradeCancel:
			attempt.state.CompareAndSwap(videoPending, videoRefused)
		}
	})
	if err := call.StartVideo(); err != nil {
		call.OnVideoState(nil)
		return errors.New("camera upgrade unavailable")
	}
	c.video = attempt
	return nil
}

func (c *OutgoingCall) VideoState() string {
	c.videoMu.Lock()
	defer c.videoMu.Unlock()
	if c.video == nil || c.ctx.Err() != nil {
		return "off"
	}
	switch c.video.state.Load() {
	case videoAccepted:
		return "accepted"
	case videoRefused:
		return "refused"
	default:
		return "pending"
	}
}

func (c *OutgoingCall) SendVideo(data []byte, rotation, intervalMicros int64) bool {
	if len(data) == 0 || len(data) > 1<<20 || rotation < 0 || rotation > 3 ||
		intervalMicros < 16_000 || intervalMicros > 1_000_000 {
		return false
	}
	c.videoMu.Lock()
	defer c.videoMu.Unlock()
	call := c.activeCall()
	if call == nil || c.video == nil || c.video.state.Load() != videoAccepted {
		return false
	}
	if c.video.rotation != int(rotation) {
		if err := call.SetVideoOrientation(int(rotation)); err != nil {
			return false
		}
		c.video.rotation = int(rotation)
	}
	return call.SendVideoWithDuration(data, time.Duration(intervalMicros)*time.Microsecond) == nil
}

func (c *OutgoingCall) StopVideo() {
	c.videoMu.Lock()
	defer c.videoMu.Unlock()
	if c.video == nil {
		return
	}
	c.video = nil
	if call := c.activeCall(); call != nil {
		call.OnVideoState(nil)
		_ = call.StopVideo()
	}
}
