package whatsappengine

import (
	"context"
	"errors"
	"io"
	"testing"
)

func TestOutgoingCallRejectsGroupsAndDisconnectedSession(t *testing.T) {
	wa := &WhatsApp{ctx: context.Background()}
	for _, recipient := range []string{"123@g.us", "123@s.whatsapp.net", "123:2@s.whatsapp.net"} {
		if call, err := wa.StartCall(recipient); call != nil || err == nil {
			t.Fatalf("StartCall(%q) = %v, %v", recipient, call, err)
		}
	}
}

func TestCallMicDropsBacklogAndStopsOnHangup(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	c := &OutgoingCall{ctx: ctx, cancel: cancel, mic: make(chan []float32, 2)}
	mic := callMic{call: c}
	if frame, err := mic.ReadFrame(); frame != nil || err != nil {
		t.Fatal("an empty source must not block or end the call")
	}
	for _, value := range []float32{1, 2, 3} {
		enqueueLatest(c.mic, []float32{value})
	}
	frame, err := mic.ReadFrame()
	if err != nil || len(frame) != 1 || frame[0] != 2 {
		t.Fatalf("audio backlog was not discarded: %v, %v", frame, err)
	}
	c.Hangup()
	if frame, err = mic.ReadFrame(); frame != nil || !errors.Is(err, io.EOF) {
		t.Fatalf("hangup left queued microphone audio available: %v, %v", frame, err)
	}
}
