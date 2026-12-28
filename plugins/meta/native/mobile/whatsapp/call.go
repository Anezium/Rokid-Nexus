package whatsapp

import (
	"errors"

	engine "github.com/Anezium/Rokid-Nexus/plugins/meta/native/internal/whatsappengine"
)

// Call is the phone's handle to a single outgoing call on the existing linked session.
type Call struct{ native *engine.OutgoingCall }

func (e *Engine) StartCall(recipient string) (*Call, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	wa, ok := e.wa.(*engine.WhatsApp)
	if !ok {
		return nil, errors.New("calling unavailable")
	}
	call, err := wa.StartCall(recipient)
	if err != nil {
		return nil, err
	}
	return &Call{native: call}, nil
}

func (c *Call) State() string        { return c.native.State() }
func (c *Call) Hangup()              { c.native.Hangup() }
func (c *Call) PushAudio(pcm []byte) { c.native.PushAudio(pcm) }
func (c *Call) PullAudio() []byte    { return c.native.PullAudio() }

func (c *Call) StartVideo() error  { return c.native.StartVideo() }
func (c *Call) StopVideo()         { c.native.StopVideo() }
func (c *Call) VideoState() string { return c.native.VideoState() }
func (c *Call) SendVideo(data []byte, rotation, intervalMicros int64) bool {
	return c.native.SendVideo(data, rotation, intervalMicros)
}
