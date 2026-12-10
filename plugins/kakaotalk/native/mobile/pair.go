package mobile

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/frrad/mooo/internal/authstate"
	"github.com/frrad/mooo/internal/protocol/macweb"
	"github.com/frrad/mooo/internal/protocol/registration"
	"github.com/skip2/go-qrcode"
)

var (
	errUnavailable = errors.New("KakaoTalk unavailable")
	errPairing     = errors.New("KakaoTalk pairing did not complete")
	profileLease   sync.Mutex
)

const profileFile = "profile.json"

func HasProfile(dir string) bool {
	store, err := authstate.Open(filepath.Join(dir, profileFile))
	if err != nil {
		return false
	}
	linked, err := store.HasCredentials()
	return err == nil && linked
}

// ForgetProfile is local-only. Callers pass the plugin's dedicated private directory.
func ForgetProfile(dir string) bool {
	if !filepath.IsAbs(dir) || filepath.Base(dir) != "kakao-session" || !profileLease.TryLock() {
		return false
	}
	defer profileLease.Unlock()
	return os.RemoveAll(dir) == nil
}

type PairingListener interface {
	OnQR(png []byte)
	OnCode(code string)
}

type Pairing struct {
	ctx    context.Context
	cancel context.CancelFunc
}

func NewPairing() *Pairing {
	ctx, cancel := context.WithCancel(context.Background())
	return &Pairing{ctx: ctx, cancel: cancel}
}

func (p *Pairing) Cancel() { p.cancel() }

// Run uses a client-owned profile and Kakao's interactive approval. A user can
// cancel at any point up to the credential commit. No QR, PIN or token is logged.
func (p *Pairing) Run(dir string, listener PairingListener) error {
	if p.ctx.Err() != nil || listener == nil || !profileLease.TryLock() {
		return errPairing
	}
	defer profileLease.Unlock()
	if HasProfile(dir) {
		return errPairing
	}
	ctx, cancel := context.WithTimeout(p.ctx, 3*time.Minute)
	defer cancel()
	if err := os.MkdirAll(dir, 0700); err != nil {
		return errPairing
	}
	path := filepath.Join(dir, profileFile)
	// A process killed mid-pair may leave an identity but never a linked profile.
	if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
		return errPairing
	}
	const appVersion, osVersion, model = "26.8.0", "26.6.2", "Mac17,3"
	store, err := authstate.Create(path, authstate.Config{
		DeviceName: "Rokid Nexus Preview", AppVersion: appVersion, OSVersion: osVersion, DeviceModel: model,
	})
	if err != nil {
		return errPairing
	}
	linked := false
	defer func() {
		if !linked {
			_ = os.Remove(path)
		}
	}()

	state, err := store.Snapshot()
	if err != nil {
		return errPairing
	}
	uuid, err := state.Identity.WireDeviceUUID()
	if err != nil {
		return errPairing
	}
	httpClient := newHTTPClient()
	defer httpClient.CloseIdleConnections()
	executor, err := registration.NewHTTPExecutor(pairHTTP{
		client: httpClient, profile: macweb.Profile{AppVersion: appVersion, OSVersion: osVersion, Language: "en"},
	})
	if err != nil {
		return errPairing
	}
	service, err := registration.NewQRRegistrationService(executor, qrValidator{})
	if err != nil {
		return errPairing
	}
	challenge, err := service.Generate(ctx, registration.QRGenerateRequest{
		Device: registration.FullDevice{Name: state.Identity.DeviceName, UUID: uuid, OSVersion: osVersion, Model: model},
	})
	if err != nil {
		return errPairing
	}
	id := challenge.Presentation.ID
	device := registration.UUIDOnlyDevice{UUID: uuid}
	defer func() {
		if !linked {
			cancelCtx, stop := context.WithTimeout(context.Background(), 3*time.Second)
			defer stop()
			if req, err := registration.BuildQRCancelRequest(registration.QRCancelRequest{ID: id, Device: device}); err == nil {
				_, _ = executor.ExecuteForm(cancelCtx, req)
			}
		}
	}()
	deadline, ok := expiry(challenge.RemainingSeconds)
	if !ok {
		return errPairing
	}
	png, err := qrcode.Encode(challenge.Presentation.Payload, qrcode.Medium, 320)
	if err != nil || ctx.Err() != nil {
		return errPairing
	}
	listener.OnQR(png)

	var shownCode string
	pollDelay := 3 * time.Second
	for waitPoll(ctx, deadline, pollDelay) {
		pollCtx, stop := context.WithDeadline(ctx, deadline)
		result, err := service.Poll(pollCtx, registration.QRLoginRequest{ID: id, Device: device})
		stop()
		if err != nil || ctx.Err() != nil || !time.Now().Before(deadline) {
			return errPairing
		}
		if result.Success != nil && result.Kind == registration.QRPollSuccess {
			credentials, ok := credentials(*result.Success)
			if !ok || store.InstallCredentials(credentials) != nil {
				return errPairing
			}
			linked = true
			return nil
		}
		pollDelay = 3 * time.Second
		if interval := result.NextRequestIntervalSeconds; interval != nil {
			if *interval < 1 || *interval > 180 {
				return errPairing
			}
			pollDelay = time.Duration(*interval) * time.Second
		}
		if result.ServerError == nil {
			return errPairing
		}
		switch result.ServerError.QROutcome() {
		case registration.OutcomeUnregisteredDevice:
			codeDeadline, ok := expiry(result.DeviceAuthRemainingSeconds)
			if !ok || !validCode(result.DeviceAuthCode) {
				return errPairing
			}
			if shownCode == "" || codeDeadline.Before(deadline) {
				deadline = codeDeadline
			}
		case registration.OutcomePending:
		default:
			return errPairing
		}
		if code := result.DeviceAuthCode; code != "" {
			if !validCode(code) {
				return errPairing
			}
			if code != shownCode {
				shownCode = code
				listener.OnCode(code)
			}
		}
	}
	return errPairing
}

func credentials(response registration.QRLoginSuccess) (authstate.Credentials, bool) {
	access, _ := response.AccessToken.Value()
	refresh, _ := response.RefreshToken.Value()
	tokenType, _ := response.TokenType.Value()
	if response.UserID == nil || *response.UserID <= 0 ||
		strings.TrimSpace(access) == "" || strings.TrimSpace(refresh) == "" || strings.TrimSpace(tokenType) == "" {
		return authstate.Credentials{}, false
	}
	material := map[string]string{"refresh_token": refresh, "token_type": tokenType}
	if value, ok := response.AutoLoginAccountID.Value(); ok {
		material["auto_login_account_id"] = value
	}
	if value, ok := response.DisplayAccountID.Value(); ok {
		material["display_account_id"] = value
	}
	data, err := json.Marshal(material)
	return authstate.Credentials{UserID: *response.UserID, AccessToken: access, AutoLoginMaterial: data}, err == nil
}

func expiry(seconds float64) (time.Time, bool) {
	if !(seconds > 0) || seconds > 3600 {
		return time.Time{}, false
	}
	return time.Now().Add(time.Duration(seconds * float64(time.Second))), true
}

func waitPoll(ctx context.Context, deadline time.Time, interval time.Duration) bool {
	timer := time.NewTimer(min(interval, time.Until(deadline)))
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return time.Now().Before(deadline)
	}
}

func validCode(code string) bool {
	if len(code) != 4 {
		return false
	}
	_, err := strconv.ParseUint(code, 10, 16)
	return err == nil
}

type pairHTTP struct {
	client  *http.Client
	profile macweb.Profile
}

func (d pairHTTP) Do(req *http.Request) (*http.Response, error) {
	if err := registration.ApplyMacClientHeaders(req, d.profile); err != nil {
		return nil, err
	}
	return d.client.Do(req)
}

func newHTTPClient() *http.Client {
	return &http.Client{Timeout: 12 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
}

type qrValidator struct{}

func (qrValidator) Validate(p registration.QRPresentation) error {
	u, err := url.Parse(p.Payload)
	if err != nil || u.User != nil || u.Fragment != "" || u.Path != "/talk/account/qrCodeLogin/info.json" {
		return errPairing
	}
	if !(u.Scheme == "" && u.Host == "" || u.Scheme == "https" && u.Host == "katalk.kakao.com") {
		return errPairing
	}
	query, err := url.ParseQuery(u.RawQuery)
	if err != nil || len(query) != 1 || len(query["id"]) != 1 || query.Get("id") != p.ID || p.ID == "" {
		return errPairing
	}
	return nil
}
