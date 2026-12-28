package mobile

import (
	"errors"
	"slices"
	"testing"

	"github.com/frrad/mooo/internal/client"
	"github.com/frrad/mooo/internal/protocol/chatmeta"
	"github.com/frrad/mooo/internal/protocol/events"
)

func unread(position int64) events.Event {
	return events.TextMessage{ChatID: 7, LogID: position, AuthorID: 2, Message: "text"}
}

// pagesOf serves positions 1..last in pages, oldest first, like the server.
func pagesOf(last, size int64) func(int64) (client.HistoryPage, error) {
	return func(cursor int64) (client.HistoryPage, error) {
		page := client.HistoryPage{Next: cursor}
		for page.Next < last && int64(len(page.Events)) < size {
			page.Next++
			page.Events = append(page.Events, unread(page.Next))
		}
		return page, nil
	}
}

func TestUnreadKeepsTheNewestMessagesWithoutAGap(t *testing.T) {
	items, err := readUnread(0, 100, pagesOf(100, 30))
	if err != nil || len(items) != maxMessages {
		t.Fatalf("got %d messages, %v", len(items), err)
	}
	for i, item := range items {
		if _, position, _ := events.MessagePosition(item); position != int64(100-maxMessages+1+i) {
			t.Fatalf("message %d has position %d", i, position)
		}
	}
}

func TestUnreadThatCannotFinishShowsNothing(t *testing.T) {
	serve := pagesOf(100, 30)
	broken := func(cursor int64) (client.HistoryPage, error) {
		if cursor >= 60 {
			return client.HistoryPage{}, errors.New("gone")
		}
		return serve(cursor)
	}
	if items, err := readUnread(0, 100, broken); err == nil || items != nil {
		t.Fatalf("got %d messages, %v", len(items), err)
	}
	stuck := func(cursor int64) (client.HistoryPage, error) { return client.HistoryPage{Next: cursor}, nil }
	if _, err := readUnread(0, 100, stuck); err == nil {
		t.Fatal("a page without progress must not loop")
	}
}

func TestALateHistoryReadDoesNotUndoADeletion(t *testing.T) {
	e, r := &Engine{self: 1}, &room{}
	e.apply(r, unread(5))
	e.apply(r, events.MessageDeleted{ChatID: 7, TargetLogID: 5})
	e.apply(r, unread(5))
	e.apply(r, unread(3))
	got := []string{}
	for _, m := range r.Messages {
		got = append(got, m.ID+" "+m.Text)
	}
	if !slices.Equal(got, []string{"3 text", "5 [Message deleted]"}) {
		t.Fatalf("got %q", got)
	}
}

func TestADirectRoomMustKeepItsOnlyPeer(t *testing.T) {
	const self = 1
	for _, tc := range []struct {
		before, now []int64
		want        bool
	}{
		{[]int64{self, 2}, []int64{2}, true},
		{[]int64{self, 2}, []int64{self, 3}, false},
		{[]int64{self, 2}, []int64{self, 2, 3}, false},
		{nil, nil, false},
	} {
		if got := sameMembers(tc.before, tc.now, self); got != tc.want {
			t.Errorf("sameMembers(%v, %v) = %t", tc.before, tc.now, got)
		}
	}
}

func TestOpenChatsAndHiddenRoomsStayOut(t *testing.T) {
	room := chatmeta.ChatData{ChatID: 7, Type: "DirectChat"}
	open, plus := room, room
	open.LinkID, plus.Type = 9, "PlusChat"
	if !supported(room) || supported(open) || supported(plus) {
		t.Fatal("only ordinary direct and group rooms are supported")
	}
}
