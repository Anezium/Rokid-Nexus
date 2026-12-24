# KakaoTalk Messages (preview)

A separate Android phone plugin with the same Nexus launcher list, scrolling
conversation and Dictate / Type / Send composer as LINE and Meta Messages.
The experimental KakaoTalk engine runs in the APK. It uses no gateway, desktop
bridge, AccessibilityService, notification capture or glasses-side APK.

## Try it

1. Install the arm64 debug APK on the Nexus phone. In Nexus, approve KakaoTalk
   Messages under Plugin access and open its settings.
2. Tap **Show pairing QR**. With the official KakaoTalk app on another device,
   scan it and approve **Rokid Nexus Preview**. If KakaoTalk asks you to
   authorize the new device, enter the four-digit code shown in Nexus.
   Use a test account. Pairing is cancelled when this screen goes away.
3. On the glasses, open **Applications › KakaoTalk Messages**. Open a direct
   conversation or private group, read the messages the server makes available,
   and dictate or type a message. Review the recipient and tap **Send**.
   A handoff is not a delivery or read receipt. Check KakaoTalk before repeating
   an unconfirmed send.
4. For OpenAI dictation, select an OpenAI transcription model and configure its
   key in the Nexus phone hub's Speech settings. This plugin does not accept or
   store an OpenAI key. It receives only the explicitly submitted composer text.

This is an unofficial secondary device and may interact with an existing
desktop link. KakaoTalk can reject or revoke its session. The QR flow and live
read/send must still be verified in this APK with a test account and the actual
glasses. **Forget this connection** only removes the app's local profile. Revoke
the corresponding linked device in the official app to sign it out there.

## Scope

- Up to 48 direct and private group conversations, ordered by recent activity.
  The server's login inventory supplies the newest message for each conversation.
  An opened conversation requests the messages after the last-seen cursor,
  when available, keeps the newest 24 and shows live messages while the
  session is open. It does not import a KakaoTalk device's local archives.
- Text only. Some media render as placeholders. Photos, pins, Open Chat,
  Secret Chat, calls, new conversations and notification monitoring are not
  part of this preview. A connection is never started in the background.
- Pairing QR and PIN stay in a secure phone window. The app does not import a
  session from another client, or ask for a KakaoTalk password. Profile and
  engine checkpoints live under the app's no-backup directory.

## Build

On Windows, with the existing Android SDK/NDK and Go available:

```powershell
./plugins/kakaotalk/native/Build-Android.ps1 -GoPath '<path-to-go.exe>'
./gradlew.bat :plugin-kakaotalk:testDebugUnitTest :plugin-kakaotalk:assembleDebug -PskipCxrGlobal=true
```

On POSIX, use `bash plugins/kakaotalk/native/build-android.sh` for the first
step. The generated APK lands under `plugins/kakaotalk/build/outputs/apk/debug`.
The Go module uses the pinned [mooo engine](https://github.com/frrad/mooo/tree/5e59f275c86ef5e37f0e5f885350caf09a1fe30f)
without its Matrix connector. The binding is a submodule of its Go namespace
because the upstream protocol and client packages are internal. No upstream
source is copied into Nexus. See **Open-source licenses** in plugin settings.

## Manual acceptance

On a test account, verify pairing and cancellation, a text send to a direct
chat and a private group, an incoming update while the chat is visible, and
reopening the launcher page after disconnection. Verify that Forget removes
the local link and that losing connection never replays an unconfirmed send.
Voice testing should use the existing Nexus **Settings › Speech** OpenAI
engine with the glasses microphone, then confirm **Send** explicitly.
