package mobile

import (
	"context"
	"encoding/json"
	"errors"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/frrad/mooo/internal/authstate"
	"github.com/frrad/mooo/internal/client"
	"github.com/frrad/mooo/internal/protocol/chatmeta"
	"github.com/frrad/mooo/internal/protocol/events"
	"github.com/frrad/mooo/internal/protocol/syncmsg"
)

const maxChats = 48
const maxMessages = 24

type ChangeListener interface {
	OnChanged()
}

type Engine struct {
	ctx       context.Context
	cancel    context.CancelFunc
	mu        sync.Mutex
	runMu     sync.Mutex
	client    *client.Client
	self      int64
	rooms     []room
	ready     bool
	listener  ChangeListener
	httpClose func()
	signedOut atomic.Bool
}

type room struct {
	ID       string    `json:"id"`
	Title    string    `json:"title"`
	Group    bool      `json:"group"`
	Messages []message `json:"messages"`
	History  string    `json:"history"`
	data     chatmeta.ChatData
	last     int64
}

type message struct {
	ID       string `json:"id"`
	Text     string `json:"text"`
	Mine     bool   `json:"mine"`
	Author   string `json:"author,omitempty"`
	position int64
	revision int64
}

func NewEngine(listener ChangeListener) *Engine {
	ctx, cancel := context.WithCancel(context.Background())
	return &Engine{ctx: ctx, cancel: cancel, listener: listener}
}

func (e *Engine) Connect(dir string) error {
	e.runMu.Lock()
	defer e.runMu.Unlock()
	if e.ctx.Err() != nil || e.client != nil || !profileLease.TryLock() {
		return errUnavailable
	}
	httpClient := newHTTPClient()
	defer func() {
		if e.client == nil {
			profileLease.Unlock()
			httpClient.CloseIdleConnections()
		}
	}()
	path := filepath.Join(dir, profileFile)
	store, err := authstate.Open(path)
	if err != nil {
		return errUnavailable
	}
	state, err := store.Snapshot()
	if err != nil || state.Credentials == nil {
		return errUnavailable
	}
	c, err := client.OpenWithOptions(path, httpClient, client.OpenOptions{FullChatList: true})
	if err != nil {
		return errUnavailable
	}
	e.client, e.self, e.httpClose = c, state.Credentials.UserID, httpClient.CloseIdleConnections
	ctx, cancel := context.WithTimeout(e.ctx, 18*time.Second)
	defer cancel()
	if err := c.Connect(ctx); err != nil {
		e.signedOut.Store(errors.Is(err, client.ErrSignedOut))
		return errUnavailable
	}
	all, err := c.ListChats(ctx)
	if err != nil {
		return errUnavailable
	}
	slices.SortStableFunc(all, func(a, b chatmeta.ChatData) int {
		if a.LastServerLogID > b.LastServerLogID {
			return -1
		}
		if a.LastServerLogID < b.LastServerLogID {
			return 1
		}
		return 0
	})
	rooms := make([]room, 0, maxChats)
	for _, data := range all {
		if !supported(data) {
			continue
		}
		r := room{ID: id(data.ChatID), Title: title(data, e.self), Group: data.Type == "MultiChat", data: data, History: "unloaded"}
		if len(data.LastChatLog) > 0 {
			if event, err := events.DecodeChatLog(data.ChatID, data.LastChatLog); err == nil {
				if m, ok := e.display(r, event); ok {
					r.add(m)
				}
			}
		}
		rooms = append(rooms, r)
		if len(rooms) >= maxChats {
			break
		}
	}
	stream, err := c.Events(ctx)
	if err != nil || e.ctx.Err() != nil {
		return errUnavailable
	}
	e.mu.Lock()
	e.rooms, e.ready = rooms, true
	e.mu.Unlock()
	go e.watch(stream)
	return nil
}

func (e *Engine) Cancel() { e.cancel() }

// SignedOut reports that KakaoTalk ended this login: only a new pairing can reconnect.
func (e *Engine) SignedOut() bool { return e.signedOut.Load() }

func (e *Engine) Close() {
	e.Cancel()
	e.runMu.Lock()
	defer e.runMu.Unlock()
	if e.client == nil {
		return
	}
	e.mu.Lock()
	e.ready, e.rooms = false, nil
	e.mu.Unlock()
	ctx, stop := context.WithTimeout(context.Background(), 5*time.Second)
	defer stop()
	if e.client.Shutdown(ctx) != nil {
		// Never release enrollment ownership while the upstream profile is still leased.
		_ = e.client.Shutdown(context.Background())
	}
	e.client = nil
	e.httpClose()
	profileLease.Unlock()
}

func (e *Engine) Snapshot() string {
	e.mu.Lock()
	defer e.mu.Unlock()
	data, _ := json.Marshal(struct {
		Ready bool   `json:"ready"`
		Chats []room `json:"chats"`
	}{e.ready, e.rooms})
	return string(data)
}

func (e *Engine) LoadHistory(roomID string) {
	e.runMu.Lock()
	defer e.runMu.Unlock()
	r, ok := e.lookup(roomID)
	if !ok || r.History != "unloaded" || e.client == nil {
		return
	}
	ctx, stop := context.WithTimeout(e.ctx, 5*time.Second)
	defer stop()
	if _, ok := e.checkRoom(ctx, r); !ok {
		e.setHistory(roomID, "limited", nil)
		return
	}
	// The login inventory supplies the single latest message and the server's
	// own last-seen cursor. The protocol cannot promise older read history.
	after, through := r.data.LastSeenLogID, r.data.LastServerLogID
	if after < 0 || through <= after {
		e.setHistory(roomID, "limited", nil)
		return
	}
	items, err := readUnread(after, through, func(cursor int64) (client.HistoryPage, error) {
		return e.client.ReadHistoryPage(ctx, r.data.ChatID, cursor, through, int(syncmsg.MaxPageSize))
	})
	if err != nil {
		e.setHistory(roomID, "limited", nil)
		return
	}
	e.setHistory(roomID, "bounded", items)
}

// readUnread follows pages up to the newest message. They arrive oldest first, so
// stopping early would show old messages beside the latest one with the gap hidden;
// a read that cannot finish returns nothing instead.
func readUnread(after, through int64, read func(cursor int64) (client.HistoryPage, error)) ([]events.Event, error) {
	var items []events.Event
	for cursor := after; cursor < through; {
		page, err := read(cursor)
		if err != nil {
			return nil, err
		}
		if page.Next <= cursor {
			return nil, errUnavailable
		}
		items, cursor = append(items, page.Events...), page.Next
		// Only the newest messages are ever shown.
		items = items[max(0, len(items)-maxMessages):]
	}
	return items, nil
}

func (e *Engine) setHistory(roomID, state string, items []events.Event) {
	e.mu.Lock()
	defer e.mu.Unlock()
	i := slices.IndexFunc(e.rooms, func(r room) bool { return r.ID == roomID })
	if i < 0 {
		return
	}
	r := &e.rooms[i]
	for _, item := range items {
		e.apply(r, item)
	}
	r.History = state
}

// Send returns a definite refusal only before a write, and never retries.
func (e *Engine) Send(roomID, expectedTitle, text string) string {
	e.runMu.Lock()
	defer e.runMu.Unlock()
	text = strings.TrimSpace(text)
	if text == "" || len([]rune(text)) > 1000 || e.client == nil {
		return "not_sent"
	}
	r, ok := e.lookup(roomID)
	if !ok || r.Title != expectedTitle {
		return "recipient_changed"
	}
	ctx, stop := context.WithTimeout(e.ctx, 4800*time.Millisecond)
	defer stop()
	if _, ok = e.checkRoom(ctx, r); !ok || ctx.Err() != nil {
		return "not_sent"
	}
	if current, ok := e.lookup(roomID); !ok || current.Title != expectedTitle {
		return "recipient_changed"
	}
	response, err := e.client.SendText(ctx, r.data.ChatID, text)
	if err != nil || response.ChatID != r.data.ChatID || response.LogID <= 0 {
		return "unconfirmed"
	}
	e.mu.Lock()
	if i := slices.IndexFunc(e.rooms, func(item room) bool { return item.ID == roomID }); i >= 0 {
		e.rooms[i].add(message{ID: id(response.LogID), Text: text, Mine: true, position: response.LogID})
		e.sort()
	}
	e.mu.Unlock()
	return "sent"
}

func (e *Engine) checkRoom(ctx context.Context, r room) (chatmeta.ChatData, bool) {
	info, err := e.client.ChatInfo(ctx, r.data.ChatID)
	current := info.ChatData
	return current, err == nil && current.ChatID == r.data.ChatID && supported(current) &&
		current.Type == r.data.Type &&
		(r.Group || sameMembers(r.data.DisplayUserIDs, current.DisplayUserIDs, e.self))
}

func sameMembers(a, b []int64, self int64) bool {
	peers := func(ids []int64) []int64 {
		out := []int64{}
		for _, v := range ids {
			if v > 0 && v != self && !slices.Contains(out, v) {
				out = append(out, v)
			}
		}
		slices.Sort(out)
		return out
	}
	pa, pb := peers(a), peers(b)
	return len(pa) == 1 && slices.Equal(pa, pb)
}

func (e *Engine) lookup(roomID string) (room, bool) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if !e.ready || e.ctx.Err() != nil {
		return room{}, false
	}
	i := slices.IndexFunc(e.rooms, func(r room) bool { return r.ID == roomID })
	if i < 0 {
		return room{}, false
	}
	r := e.rooms[i]
	r.Messages = nil
	return r, true
}

func (e *Engine) watch(stream <-chan events.Result) {
	defer func() {
		e.mu.Lock()
		e.ready = false
		e.mu.Unlock()
		e.changed()
	}()
	for {
		select {
		case <-e.ctx.Done():
			return
		case result, ok := <-stream:
			if !ok {
				return
			}
			if result.Err == nil && result.Event != nil && e.update(result.Event) {
				e.changed()
			}
		}
	}
}

func (e *Engine) changed() {
	if e.ctx.Err() == nil && e.listener != nil {
		e.listener.OnChanged()
	}
}

func (e *Engine) update(event events.Event) bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	chatID, _, _ := events.MessagePosition(event)
	switch v := event.(type) {
	case events.ChatLeft:
		chatID = v.ChatID
	case events.MemberRemoved:
		if v.UserID == e.self {
			chatID = v.ChatID
		}
	}
	i := slices.IndexFunc(e.rooms, func(r room) bool { return r.data.ChatID == chatID })
	if i < 0 {
		return false
	}
	switch v := event.(type) {
	case events.ChatLeft:
		e.rooms = slices.Delete(e.rooms, i, i+1)
		return true
	case events.MemberRemoved:
		if v.UserID == e.self {
			e.rooms = slices.Delete(e.rooms, i, i+1)
			return true
		}
	}
	if !e.apply(&e.rooms[i], event) {
		return false
	}
	e.sort()
	return true
}

func (e *Engine) sort() {
	slices.SortStableFunc(e.rooms, func(a, b room) int {
		al, bl := max(a.last, a.data.LastServerLogID), max(b.last, b.data.LastServerLogID)
		if al > bl {
			return -1
		}
		if al < bl {
			return 1
		}
		return 0
	})
}

func (e *Engine) apply(r *room, event events.Event) bool {
	switch v := event.(type) {
	case events.MessageDeleted:
		r.add(message{ID: id(v.TargetLogID), Text: "[Message deleted]", position: v.TargetLogID, revision: 1 << 62})
		return true
	case events.DeletedMessage:
		r.add(message{ID: id(v.LogID), Text: "[Message deleted]", position: v.LogID, revision: 1 << 62})
		return true
	case events.MessageEdited:
		if v.Modified == nil {
			return false
		}
		if m, ok := e.display(*r, v.Modified); ok {
			r.add(m)
			return true
		}
		return false
	default:
		if m, ok := e.display(*r, event); ok {
			r.add(m)
			return true
		}
		return false
	}
}

func (r *room) add(m message) {
	if m.position <= 0 {
		return
	}
	// A late history read must not undo a live edit or deletion.
	if i := slices.IndexFunc(r.Messages, func(other message) bool { return other.ID == m.ID }); i >= 0 {
		if r.Messages[i].revision <= m.revision {
			r.Messages[i] = m
		}
		return
	}
	r.Messages = append(r.Messages, m)
	r.last = max(r.last, m.position)
	slices.SortFunc(r.Messages, func(a, b message) int {
		if a.position < b.position {
			return -1
		}
		if a.position > b.position {
			return 1
		}
		return 0
	})
	if len(r.Messages) > maxMessages {
		r.Messages = slices.Clone(r.Messages[len(r.Messages)-maxMessages:])
	}
}

func (e *Engine) display(r room, event events.Event) (message, bool) {
	_, position, ok := events.MessagePosition(event)
	if !ok || position <= 0 {
		return message{}, false
	}
	var text string
	var from, revision int64
	switch m := event.(type) {
	case events.TextMessage:
		text, from, revision = m.Message, m.AuthorID, m.Revision
	case events.ReplyMessage:
		text, from = m.Message, m.AuthorID
	case events.PhotoMessage:
		text, from = "[Photo in KakaoTalk]", m.Message.AuthorID
	case events.StickerMessage:
		text, from = "[Sticker in KakaoTalk]", m.AuthorID
	case events.UnsupportedMessage:
		text, from = "[Open in KakaoTalk]", m.AuthorID
	default:
		return message{}, false
	}
	if strings.TrimSpace(text) == "" {
		return message{}, false
	}
	author := ""
	for i, userID := range r.data.DisplayUserIDs {
		if userID == from && i < len(r.data.DisplayNicknames) {
			author = r.data.DisplayNicknames[i]
			break
		}
	}
	return message{ID: id(position), Text: clip(text, 1400), Mine: from == e.self, Author: clip(author, 50), position: position, revision: revision}, true
}

func supported(r chatmeta.ChatData) bool {
	return r.ChatID > 0 && r.LinkID == 0 && (r.Type == "DirectChat" || r.Type == "MultiChat") && (r.Meta == nil || !r.Meta.ChatHide)
}
func title(r chatmeta.ChatData, self int64) string {
	if r.Meta != nil && strings.TrimSpace(r.Meta.Name) != "" {
		return clip(strings.TrimSpace(r.Meta.Name), 80)
	}
	var names []string
	for i, nick := range r.DisplayNicknames {
		if i < len(r.DisplayUserIDs) && r.DisplayUserIDs[i] == self {
			continue
		}
		if name := strings.TrimSpace(nick); name != "" {
			names = append(names, name)
		}
		if len(names) == 3 {
			break
		}
	}
	if len(names) > 0 {
		return clip(strings.Join(names, ", "), 80)
	}
	if r.Type == "MultiChat" {
		return "KakaoTalk group"
	}
	return "KakaoTalk conversation"
}
func clip(text string, limit int) string {
	runes := []rune(text)
	if len(runes) > limit {
		return string(runes[:limit])
	}
	return text
}
func id(value int64) string { return strconv.FormatInt(value, 10) }
