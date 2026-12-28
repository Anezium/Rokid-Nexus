package mobile

import (
	"testing"

	"github.com/frrad/mooo/internal/protocol/registration"
)

func TestQRPresentationIsBoundToKakaoAndChallenge(t *testing.T) {
	const path = "/talk/account/qrCodeLogin/info.json"
	for _, tc := range []struct {
		payload string
		want    bool
	}{
		{path + "?id=test-id", true},
		{"https://katalk.kakao.com" + path + "?id=test-id", true},
		{"http://katalk.kakao.com" + path + "?id=test-id", false},
		{"https://example.test" + path + "?id=test-id", false},
		{path + "?id=other", false},
		{path + "?id=test-id&id=other", false},
		{path + "?id=test-id&another=value", false},
	} {
		got := qrValidator{}.Validate(registration.QRPresentation{ID: "test-id", Payload: tc.payload}) == nil
		if got != tc.want {
			t.Errorf("Validate(%q) = %t; want %t", tc.payload, got, tc.want)
		}
	}
}

func TestConfirmCodeIsFourDigits(t *testing.T) {
	if !validCode("0416") || validCode("12A4") || validCode("12345") || validCode("４１２３") {
		t.Fatal("only four ASCII digits are accepted")
	}
}
