# RokidBus — current bus specification

Status: API version 3. This main text describes the current contract. Superseded
Round A/API v1 and API v2 details are retained only in the historical appendix.

## Non-negotiable constraints (validated on hardware, do not re-derive)

- **CXR-M is banned.** Phone side rides **CXR-L only** (AIDL bind into Hi Rokid's
  `com.rokid.sprite.aiapp...MEDIA_STREAM_SERVICE` via the CxrGlobal wrapper). Exactly
  **one** CXR-L session may exist on the phone: the phone hub owns it. No client app
  ever links CXR-L/CXR-M directly.
- Glasses side uses **CXR-S** (`com.rokid.cxr.CXRServiceBridge`) — the glasses hub owns
  the subscription. Clients never subscribe themselves.
- **Data plane** = the hub-owned custom-UUID RFCOMM SPP socket already validated:
  UUID `0b005957-ec6d-4af5-bcba-6c786c46634e`, glasses = server
  (`listenUsingInsecureRfcommWithServiceRecord`), phone = client. The current
  validated device-selection logic tries its configured bonded device address
  first and its configured bonded name second; public docs do not retain either value.
  SPP is usable only after the authenticated transport handshake below.
  Never call `cancelDiscovery()` (needs BLUETOOTH_SCAN).
- Glasses hub is anchored on an **AccessibilityService** (armed once via ADB, appended
  to Relay's service — never overwrite the secure setting). `startService` on an idle
  package is blocked (Android 12 bg limits): the supervisor mechanism is
  **bindService(BIND_AUTO_CREATE)**. Package visibility: the hub needs a `<queries>`
  entry (use the intent-action form below, not per-package).
- Glasses-side internet goes through the phone hub HTTP proxy over the bus. The
  protected camera workflow may temporarily request hub-owned Wi-Fi changes through
  `/glasses/wifi/request`; ordinary clients cannot use that control path.
- Reference for CXR-L auth + lifecycle patterns: `E:\Tools\Rokid\Rokid Relay\phone\src\main\java\com\anezium\rokidrelay\phone\CxrLAuth.kt`
  (Hi Rokid AuthorizationActivity → token) and `RelayBridge.kt` (CXRLink lifecycle,
  reconnect, `ICXRLinkCbk`). Glasses CXR-S pattern: `Rokid Relay\glasses\...\RelayBridge.kt`
  (`CXRServiceBridge.subscribe(key, cb)`, `onReceive(msgType, caps, data)`).

## Modules

| Module | Type | Package | Contents |
|---|---|---|---|
| `:shared` | kotlin lib | `com.anezium.rokidbus.shared` | envelope + frame codec |
| `:ink-engine` | kotlin lib | `com.anezium.rokidbus.ink` | bounded `.ink` compiler, binding engine, render document/patch codec, and wire validation |
| `:bus-client` | android lib | `com.anezium.rokidbus.client` | AIDL files + `BusClient` wrapper + `BusClientService` base |
| `:phone-hub` | app | `com.anezium.rokidbus.phone` | FGS hub: CXR-L owner, SPP client, AIDL server, HTTP proxy, auth UI |
| `:glasses-hub` | app | `com.anezium.rokidbus.glasses` | a11y anchor, CXR-S owner, SPP server, AIDL server, supervisor |
| `:phone-client-probe` | app | `com.anezium.rokidbus.phoneprobe` | sample client using `:bus-client` |
| `:glasses-client-probe` | app | `com.anezium.rokidbus.clientprobe` | sample client using `:bus-client` |
| `:plugin-assistant`, `:plugin-relay`, `:plugin-tasker`, `:plugin-feeds`, `:plugin-lens`, `:plugin-transit`, `:plugin-lyrics`, `:plugin-media`, `:plugin-photosync`, `:plugin-wireless-adb`, `:plugin-sample` | apps | `com.anezium.rokidbus.plugin.*` | external headless plugin APKs built on `:bus-client` (sources under `plugins/` and `plugin-feeds/`) |

## Wire envelope and binary frames

JSON uses `{ "v":1, "path":"/x/y", "id":"<uuid>", "payload":{...} }`.
The inner frame body remains bounded to 2 MiB. Its first byte selects the
current frame format:

- `0x7B` (`{`) → JSON envelope, with the whole body parsed as JSON.
- `0x01` → binary frame: `[0x01][u16 BE headerLen][header JSON UTF-8][raw data]`.
  The header is `{"v":1,"path":"...","id":"...","meta":{...}}`; `meta` is
  optional and becomes `BusEnvelope.payload`, while the raw body becomes
  `BusEnvelope.binary`.

CXR control plane: the same JSON bytes as a custom-cmd payload under the single key
`"rokidbus"` in both directions (phone: CXRLink custom cmd / `onCustomCmdResult`;
glasses: `CXRServiceBridge.subscribe("rokidbus", …)` / its send-command counterpart —
copy the exact API usage from Relay's bridges).

Binary envelopes are SPP-only and never use the CXR control plane. Remote binary
delivery fails with `NO_DATA_PLANE` while SPP is down, never wake-binds a sleeping
client, and is not queued. Local Binder delivery is capped at 512 KiB; larger frames
remain hub-internal. JSON keeps the 3 KiB CXR-else-SPP routing rule.

## Authenticated SPP transport v1

The UUID and insecure RFCOMM socket APIs remain unchanged. The phone continues
selecting a bonded glasses device; bonding alone does not authorize a Nexus
peer. Both hubs must support this transport version. SPP never falls back to
legacy unauthenticated framing, and `SPP_DATA_UP` means an authenticated session,
not merely an accepted or connected Bluetooth socket. Plugin API v3, the inner
envelope version, capabilities and grants are unchanged.

### Pair enrollment over CXR only

The phone generates a 32-byte `SecureRandom` pairing key and persists it before
sending a JSON control envelope over its authorized CXR-L session:

```json
{"v":1,"path":"/hub/spp/provision","id":"<uuid>","payload":{"version":1,"key":"<32 bytes, standard padded Base64>"}}
```

The glasses consume this envelope at the CXR-S receive boundary, before normal
bus dispatch. `/hub/spp` and `/hub/spp/*` are reserved transport controls and are
rejected on Binder and SPP ingress; they are not plugin routes, receive prefixes
or capabilities. Unknown provisioning versions, malformed keys and binary
offers are ignored. No provisioning payload enters the bus journal or logs.

Each hub wraps its pairing key with AES-256-GCM under an app-private Android
Keystore key. The versioned wrapper is stored atomically in `noBackupFilesDir`;
no plaintext key is persisted. Missing or unreadable keys cannot authorize SPP;
a failed save cannot activate a new enrollment. A missing phone key may be
generated only with a ready authorized CXR identity. A phone read/unwrap error
may recover through that same CXR enrollment path: persist and read back a new
key before offering it, replacing the unreadable record atomically. Offline
attempts remain read-only and fail closed. Repeated storage failures retry the
same replacement rather than continually generating keys. The glasses hold one current
phone enrollment. The phone stores a separate random key for each current CXR
identity: the serial number from `GlassInfo` / `onGlassDeviceInfo`, falling back
to the CXR device name, then one `current` identity if neither is available.
Identity namespaces are distinct and key filenames are hashed. The key is bound
to the Hi Rokid-authorized CXR session; with several glasses the key follows the
currently CXR-connected pair. Enrollment does not require a Bluetooth-address
mapping. The phone reoffers the persisted key on every CXR connection, when the
CXR identity changes, and before SPP attempts while CXR is up. This also restores
enrollment after a glasses reset. Key storage and provisioning run off the main
thread.

On CXR reconnect, provisioning waits for device info from the new connection;
only after four seconds without a serial number or device name may it offer the
`current` fallback key. Duplicate connection/device-info callbacks do not reoffer
the key, and stale timeouts are ignored. SPP attempts wait for this identity
resolution too. A ready identity resets and wakes the SPP reconnect backoff;
it does not start a second connection loop. Reoffering the same persisted key
preserves a live SPP session.

SPP attempts use the current CXR identity's key. Without CXR, the phone loads the
key from the last successfully authenticated binding for the selected SPP address,
falling back to the last used identity. Offline attempts never generate keys.
Only a successful mutual handshake records an SPP-address-to-CXR-identity binding;
Bluetooth selection and CXR send success do not establish one. These bindings and
the last identity are stored atomically in non-backup app storage. A key mismatch
closes the attempt, logs no secrets and uses the normal reconnect backoff, without
regenerating or deleting either key or replacing a confirmed binding. If CXR and
SPP select different glasses, the handshake fails closed until the selected SPP
peer has the current CXR session's key.

An identical offer is a no-op. A different key received over trusted CXR replaces
the enrollment only after successful persistence and closes every active or
pending SPP socket. A valid offer arriving before server startup is persisted
for the next start. Key installation and storage I/O run off the main thread.

CXR send success is not an acknowledgement of delivery. The SPP handshake proves
that both hubs have the same key, so enrollment does not depend on the reverse
CXR callback (which some Hi Rokid releases fail to deliver). A lost offer is
retried with the same persisted key. Without a key the glasses close SPP sockets
without reading commands. An old phone therefore retains only the existing CXR
path; a new phone connecting to old glasses likewise never sends legacy SPP
frames. Small JSON can still use CXR; binary and large JSON require authenticated
SPP and return `NO_DATA_PLANE` until first key delivery and authentication. This
includes media sync and Wireless ADB data-plane traffic. Existing CXR delivery
limitations still apply.

### Mutual handshake

Every socket starts with four fixed-size handshake records, without a length
prefix: `ASCII("NXSP") || 0x01 || type:u8 || payload`. Integers in this section
are big-endian. `D` is ASCII `RokidBus-SPP-v1` followed by one NUL byte; `K` is
the pair key, and `P` and `G` are fresh, independently generated 32-byte nonces.
All HMACs use SHA-256 and the full 32-byte output. Labels are ASCII, without a
terminating NUL. Concatenation is written `||`. Derive a separate handshake
key with HKDF-SHA256 before computing any proof:

- `PRK_auth = HMAC(D, K)` (Extract with protocol-domain salt).
- `K_auth = HMAC(PRK_auth, D || "handshake-auth" || 0x01)` (one Expand block).

The pair key is never used directly as a proof MAC key. Frame keys are derived
separately below.

| Step | Direction | Type | Payload |
|---|---|---|---|
| Hello | Phone → glasses | 1 | `P` |
| Challenge | Glasses → phone | 2 | `G || HMAC(K_auth, D || "glasses-proof" || P || G)` |
| Proof | Phone → glasses | 3 | `HMAC(K_auth, D || "phone-proof" || P || G)` |
| Ready | Glasses → phone | 4 | `HMAC(K_auth, D || "glasses-ready" || P || G)` |

The phone verifies Challenge before sending Proof and verifies Ready before
publishing SPP availability. Glasses verify Proof before sending Ready and
publishing the socket. Comparisons use `MessageDigest.isEqual`. Unknown magic,
version, type, truncated records, equal local/remote nonces or invalid proofs
close the socket. Each process rejects its last 256 observed peer nonces;
fresh local nonces also defeat old transcripts after cache eviction or restart.
The glasses record a phone nonce when receiving Hello; the phone records a
glasses nonce only after verifying Challenge.

Each hub closes a stalled handshake after five seconds. The glasses also require
a complete Hello within one second of admission; a partial Hello does not extend
that deadline, and completing Hello does not extend the overall deadline.
The glasses permit at most one pending handshake. A `BOND_BONDED` candidate may
replace a pending unbonded candidate, but cannot replace a bonded pending peer
or an authenticated session. Unbonded candidates cannot replace any candidate;
their starts are rate-limited to one per second. Bonded candidates bypass that
rate limit, but must still complete the same cryptographic authentication.
Bonded-peer priority is based on the Bluetooth address and can be spoofed by
address impersonation; it is only an availability defense against unbonded peers,
not authentication.
While an authenticated connection exists, additional sockets are closed without
changing the active output or link state. Timeout, failure and cleanup apply
only to the candidate that created them, never to another connection.

### Authenticated frames

Derive independent directional keys using HKDF-SHA256 (RFC 5869):

- `PRK = HMAC(P || G, K)` (Extract: salt is `P || G`).
- `Kpg = HMAC(PRK, D || "phone-to-glasses" || 0x01)` (one Expand block).
- `Kgp = HMAC(PRK, D || "glasses-to-phone" || 0x01)` (one Expand block).

After Ready, each SPP frame is:

```text
length:u32 || 0x02 || sequence:u64 || innerBody || tag:32 bytes
```

`innerBody` is the existing JSON (`0x7b`) or binary (`0x01`) frame body, without
its old length prefix. `length = 1 + 8 + innerBody.size + 32`, between 42 and
2 MiB + 41. `tag = HMAC(Kdirection, D || length || 0x02 || sequence || innerBody)`.
The MAC authenticates the exact serialized bytes, including length and counter;
receivers verify it before parsing the inner JSON or binary frame.

Each direction has its own counter, starting at zero and increasing by exactly
one per frame. Values must be less than `2^63 - 1`; reconnect before exhaustion.
Writes, counter allocation and flush are serialized per session. A wrong MAC,
repeated/skipped counter, legacy frame, unknown format, truncated or oversized
frame invalidates the session and closes the socket. No rejected frame reaches
a hub dispatcher, and a failed session cannot send further frames.

This protocol authenticates peers and frame integrity; it does not encrypt
payloads or provide forward secrecy. Confidentiality still depends on the
Bluetooth/CXR transport. The trust root is Hi Rokid's authorized CXR channel;
compromised hubs, Hi Rokid or firmware remain outside this protection. Radio
connection flooding and transparent relaying of an intact authenticated stream
are not prevented. Secure RFCOMM or a glasses-side bond restriction would need
separate firmware/pairing validation; neither replaces the application proof.

## Binder plugin registration v3

Bus API v3 preserves the first six AIDL transactions in their original order
and appends `registerPlugin(packageName, pluginId, callback)`, `capabilities()`,
and `approvedCapabilities(pluginId)`.
Phone plugins declare one exported service for
`com.anezium.rokidbus.action.PLUGIN`. The hub derives the principal from the
Binder calling UID, package ownership, the service manifest, and the current
signing-certificate SHA-256 digest. Client payloads never supply trusted UID,
certificate, route prefixes, or surface ownership.

Descriptor metadata keys are `com.anezium.rokidbus.plugin.ID`,
`.DISPLAY_NAME`, `.API_VERSION`, `.CAPABILITIES`, `.RECEIVE_PREFIXES`,
`.SETTINGS_ACTIVITY`, and `.LAUNCHABLE`, plus the optional `.SKILLS` and
`.SKILLS_CLIENT` keys that request the skills grants (see *Skills v1*). Plugin IDs match
`[a-z][a-z0-9._-]{2,63}`. Capability values are `surfaces`, `ink_surface`,
`microphone`, `stt`, `tts`, `http_proxy`, `camera`, `mediasync`, `assistant`,
and `wireless_debugging`; unknown values invalidate the
descriptor. Current hubs also know `skills_provider` and `skills_client`,
which plugins request through the skills keys instead, so that older hubs
keep loading them. Grants are keyed by package, plugin ID, and signing digest and are
never implied by installation.

Phone-local Android platform access is outside this bus contract. For example,
Assistant talks directly to the phone's Calendar Provider under its own Android
runtime permissions; those calls never cross a hub and add no path, feature bit,
receive prefix, or descriptor capability. A future calendar exchange involving
the glasses or either hub would require a separately specified and authorized
wire contract; the current provider integration must not be represented as one.

Legacy `register(clientId, prefixes, callback)` remains ABI-compatible for
same-UID hub internals and explicit debug-probe compatibility. Release hubs
reject unknown external legacy callers. Phone approval does not authorize an
arbitrary glasses-side companion; release glasses hubs remain closed to those
clients until companion provisioning has its own identity design.

## External plugin lifecycle v1

The public SDK cold-starts through the exported plugin service; it does not use a
process-local factory or require an Activity to run first. The hub sends these
reserved, hub-to-plugin paths only to the verified principal:

- `/system/plugin/registration`
- `/system/plugin/open`
- `/system/plugin/close`
- `/system/plugin/input`
- `/glasses/device-info`

Lifecycle payloads include `version`, `type`, `id`, and `pluginId`. On
`/system/plugin/open`, `type` says why the hub is opening the plugin
(`PluginOpenTypes`): `open` for a deliberate open — the glasses launcher or
*Open* on the phone — `ai_assist` when the assist button handed over (a
follow-up on `/system/plugin/ai-assist` carries the gesture id and whether the
button is still held), `adopted` when a restarted hub found the plugin already
on the glasses, `resume` when an audio-backgrounded plugin returns to the active
slot, `camera_session_open` for a camera session, and `composer_tool` when a
composer tool on one of the plugin's conversation pages opened its immersion
(launcher bundle v5): the payload then carries `context`, see "Composer tools
and message thumbnails (bundle v5)". A receiver treats any value it does not
know as `open`. Input also
includes the plugin-local `localSurfaceId`, `keyCode`, and `action`. Version 1
receivers ignore unknown fields and ignore duplicate event IDs. SDK lifecycle
callbacks are serialized on the Android application main thread.

An ordinary `/surface/hide` of the plugin's last surface is still a self-close:
the hub sends `/system/plugin/close`, hides owned surfaces, and unbinds the
service. Since phone hub 1.4.10, a plugin may instead add the boolean field
`detach:true` to that final
hide. The phone grants this opt-in only while the same verified plugin holds the
ACTIVE local audio lease. A granted detach removes the plugin from the active
slot, cancels its active-slot watchdogs, leaves it bound in the dedicated
background slot, and sends `/system/plugin/close` with `type:"background"`.
The launcher is then free for another plugin. A missing/false `detach`, or a
detach without that active lease, follows the ordinary self-close path exactly.

While backgrounded, opening the same plugin from the launcher or phone moves it
back to the active slot without rebinding and sends `/system/plugin/open` with
`type:"resume"`. When its audio lease ends for any reason — release, link-down
revoke, user Stop, binder cleanup, or other hub teardown — the hub sends the
final `/system/plugin/close` with `type:"closed"` and unbinds it. An absent or
unknown close type always means a full close; old SDKs therefore fail closed.
There is no background slot without an active audio lease, and this lifecycle
adds no descriptor field, capability, grant, or approval step.

`/glasses/device-info` is a zero-capability, phone-hub-to-plugin version-1 JSON
message carrying `type=glasses_device_info`, `id`, `pluginId`, `deviceName`,
`batteryLevel`, `sound`, `brightness`, `systemVersion`, `isCharging`, and
`wearingStatus` — the hardware serial number (`GlassInfo.sn`) is deliberately
never included, matching `GlassInfo`'s own `redactedSn` precedent for this
sensitive field. The AI-assist start/stop edges use the direct callback below
rather than a bus path.

Plugins send only local surface IDs such as `main`. After capability and
principal checks, the phone hub injects `ownerPluginId`, rewrites the wire ID to
`pluginId:localSurfaceId`, and assigns the monotonic sequence. Plugins never
supply a trusted owner or global sequence.

## Surface protocol v1

Plugins do not install glasses APKs. All phone plugins, including Lens, run as
external headless APKs; the phone registry contains no built-ins. Plugins push
declarative surfaces over the existing bus, and the glasses hub renders them locally
with the shared Rokid Nexus phosphor visual language.

Phone to glasses:

- `/surface/show` shows or replaces a surface.
- `/surface/update` updates an existing surface idempotently.
- `/surface/hide` hides a surface. On the plugin's last surface it may carry
  `detach:true` for the lease-bounded background transition defined above.
- `/launcher/list` sends the available phone-side plugins to the glasses launcher.
  Each entry is `{id, displayName, iconKey?, pageSessionVersion?, launchable?}`;
  `launchable: false` marks a page provider without a full app, sent only to
  glasses announcing launcher bundle v7 (see "Row icons and pages-only
  applications (bundle v7)").

Glasses to phone:

- `/surface/input` reports key input while a surface is visible.
- `/surface/text-committed` reports what the wearer typed or that they
  cancelled, for a card's `editable` field. See "Editable field" below.
- `/launcher/open` asks the phone hub to open a plugin: `{pluginId}`, plus the
  optional `context` of a composer tool (launcher bundle v5).

Every surface payload carries:

```json
{
  "surfaceId": "lyrics",
  "seq": 42,
  "kind": "card"
}
```

`seq` is monotonic per `surfaceId`. Because there is no ordering guarantee across
CXR-L and SPP, the glasses renderer MUST drop any show, update or
hide whose `seq` is not newer than the last accepted sequence for that surface.
Messages are idempotent: the phone can resend the latest complete state at any time.
Timed-line and media anchor-only updates may also include a `contentKey`; the glasses
hub merges such updates only into an active surface with the same kind and key, so an
anchor that overtakes a full payload cannot replace it with an incomplete surface.

Surface kinds v1:

- `card`: `title`, optional `subtitle`, optional `footer`, and `lines` as an
  array of strings or row objects. A row object carries `text` plus any of
  `badge`, `trail`, `sub`, `tone`, and `selected`. A card whose rows use `sub`,
  `tone`, or `selected` renders as a **list** — secondary lines, a weight per
  row, and a selection rail the glasses draw — rather than as plain text.
  `tone` is one of `alert`, `normal` (the default), `dim`, or `body`; a `body`
  row wraps as prose and puts its `badge` in a label column beside it. See
  [surface-list-rows.html](docs/surface-list-rows.html).
- `reader`: `title`, optional `subtitle`/`footer`/`contentKey`, a complete
  `segments` document, and an optional `readerAnchor`. The renderer owns
  wrapping and scrolling; see the reader contract below.
- `timed-lines`: `title`, optional `subtitle`/`footer`, full `lines` as
  `{ "timeMs": 1234, "text": "..." }`, an `anchor`, and an optional layout.
  `placement` is `center` (the default: the active line fills the middle and
  the next line sits at the bottom) or `top` (the active line starts near the
  top with the next line right under it). `textSize` is `small`, `normal` (the
  default) or `large`; long lines still shrink to fit either way. Defaults are
  omitted from the wire, and an absent or unrecognised value reads as the
  default, so an older glasses hub keeps its centered layout. A payload that
  carries `lines` states the whole layout; an anchor-only update inherits the
  layout of the timed-lines surface it merges into.
- `media`: `title`/`subtitle` shell labels, `mediaTitle`, optional
  `mediaArtist`/`mediaAlbum`, optional mono or binary `artwork`, and an `anchor`.
- `image`: a real JPEG or PNG carried as an SPP binary frame. The binary-frame
  `meta`/`BusEnvelope.payload` object is:

```json
{
  "surfaceId": "feed:main",
  "seq": 43,
  "kind": "image",
  "imageVersion": 1,
  "contentKey": "tweet-123-photo-1",
  "mimeType": "image/jpeg",
  "pixelWidth": 480,
  "pixelHeight": 320,
  "sha256": "64-lowercase-hex-characters",
  "title": "Optional title",
  "caption": "Optional caption",
  "footer": "Optional footer",
  "handlesBack": false
}
```

`imageVersion` is exactly `1`. `contentKey` is required, non-empty, and at most
128 characters. `mimeType` is exactly `image/jpeg` or `image/png`. `pixelWidth`
and `pixelHeight` are the actual decoded dimensions: each is in `1..512`, and
their product is at most `512 * 512`. `sha256` is the lowercase hexadecimal
SHA-256 of the compressed binary bytes. `title` follows the card title limit
(120 characters); `caption` and `footer` follow the card line limit (240
characters). `handlesBack` has the same semantics as on a card.

The compressed image is required and is carried only in `BusEnvelope.binary`.
An `image` show/update sent as JSON, with a null or empty binary body, with a body
larger than 65,536 bytes, with a mismatched MIME/dimension/hash, or with invalid
metadata is rejected. The 2 MiB general SPP frame ceiling and 512 KiB Binder
ceiling do not enlarge this public image allowance. Producers SHOULD downscale
and compress on the phone and target 20--40 KiB.

Image lifecycle is otherwise identical to `card`: `/surface/show` shows or
replaces, `/surface/update` replaces the current image, and `/surface/hide`
hides it. The same phone-assigned monotonic per-`surfaceId` `seq` rule applies.
An async decode result may be published only while its `surfaceId`, `seq`, and
`contentKey` are still current; replacement or hide invalidates older work.

The phone hub enforces a minimum 150 ms interval between accepted image frames
for each wire `surfaceId`. Faster frames are rejected, never silently dropped.
Stable image error codes returned on `/error` are:

- `CAPABILITY_NOT_AVAILABLE`: the renderer announcement is absent or SPP is down.
- `INVALID_IMAGE`: metadata, MIME, dimensions, body, or SHA-256 validation failed.
- `IMAGE_TOO_LARGE`: the compressed body exceeds 65,536 bytes.
- `IMAGE_RATE_LIMITED`: the per-surface 150 ms interval has not elapsed.

### Reader surface

A reader is a continuous long-form document rather than a table of card rows.
The plugin sends the whole document and does not pre-wrap, clamp, window, or
page it:

```json
{
  "surfaceId": "conversation",
  "kind": "reader",
  "title": "Conversation",
  "subtitle": "3 turns",
  "footer": "tap · back",
  "contentKey": "conversation-42",
  "readerAnchor": "top",
  "segments": [
    { "kind": "header", "text": "CX · 5 min ago", "emphasis": true },
    { "kind": "prose", "text": "The complete response wraps on the glasses." },
    { "kind": "aside", "text": "⋯ searched 3 sources" }
  ]
}
```

`title` is required, non-blank, and at most 120 characters. `subtitle` and
`footer` are optional and at most 240 characters each; `contentKey` is optional
and at most 128 characters. `segments` contains 1 through 240 objects. Every
segment has a known `kind` and `text` of at most 4,096 characters, and the sum
of all segment text is at most 40,000 characters. Null shell fields are omitted,
as is `emphasis` when false. The phone adds verified ownership and the monotonic
wire `seq` in the same way it does for a card.

`readerAnchor` is optional and says where reading begins. It is `bottom` or
`top`, and the distinction it draws is stream-shaped versus document-shaped
content. `bottom` is the default and is omitted from the wire payload: the
surface opens at the end, an update stays pinned there when the wearer was
already near the end, and otherwise restores the previous offset — a chat, a
log, an agent transcript. `top` opens the surface at the start and never
follows the tail, so an update always restores where the wearer had scrolled
to — an article, a recipe, a saved note. An absent or unrecognised value is
read as `bottom`, so a glasses hub older than 1.4.3 opens at the bottom as
before. Like a timed-line or media anchor, an update that omits the field
inherits the active surface's anchor when it merges into a reader with the same
`surfaceId` and a matching or blank `contentKey`, and otherwise falls back to
`bottom`.

Segment kinds are:

- `header`: a quiet line introducing a turn. When `emphasis` is true, the
  leading token before the first `·` is rendered bright; otherwise it uses the
  normal text colour. The leading token is bold in both cases.
- `prose`: full-width body text with renderer-owned wrapping and no line clamp.
  An empty prose segment is retained as a paragraph break.
- `aside`: a small muted event line. It has no renderer-added prefix.

Receivers skip unknown segment kinds for forward compatibility and defensively
truncate all reader fields to these caps rather than rejecting or crashing the
active HUD. Reader surfaces carry no card lines, timed lines, media, artwork, or
image. `contentKey`, replacement, sequencing, and stale-message handling are the
same as for `card`.

### Editable field

A `card` may carry an `editable` object in place of a read-only `lines` body,
turning it into one bounded, focusable text field — the one way a plugin gets
typed input back from the wearer. It takes ordinary Android text input, so a
keyboard bonded to the glasses works, and so does the phone's own Keyboard &
remote screen, which types into the glasses' Nexus IME:

```json
{
  "surfaceId": "relay:reply",
  "seq": 5,
  "kind": "card",
  "title": "Reply",
  "lines": [],
  "editable": {
    "label": "Optional label",
    "placeholder": "Type your reply…",
    "initialText": "Optional prefill",
    "submitLabel": "Send",
    "inNotice": true
  }
}
```

`label` and `placeholder` are at most 64 characters, `submitLabel` at most 24,
and `initialText` at most 512 UTF-16 code units; all four are optional. The
glasses hub renders this as a real focusable `EditText` — unlike a plain
card's non-interactive body, and unlike a notice band, which is
non-focusable and can never host one — so ordinary Android input from a
bonded hardware keyboard or the phone keyboard reaches it directly.
`show`/`update`, `seq`, replacement, `SURFACE_BUSY`, and BACK ownership are
otherwise identical to an ordinary card, and there is no separate plugin
grant: this authorizes under `surfaces`. The glasses hub does announce
support, though — feature bit `2048` (`EDITABLE_SURFACE`) with
`editableSurfaceVersion == 1` — and the phone exposes that bit to plugins only
while `SPP_DATA_UP` holds, since an open field is a live moment, not state it
can replay on reconnect. A hub that predates the bit shows the card and never
commits it, so a plugin that offers typing checks the bit first and falls back
(Relay falls back to dictation).

`inNotice` (optional, absent means `false`) asks for the field to be drawn
inside the plugin's own notice band, the way an inline reply sits under a
notification. The band cannot host a field, so the glasses keep the real
`EditText` on the surface activity and draw a local copy of its text and caret
in the band in place of the band's action row. That copy never crosses the bus:
the plugin still receives exactly one commit. It applies only while a band
owned by the same plugin is visible; otherwise, and on a hub that predates the
field, the card renders as described above. While the band carries the field,
the surface activity draws nothing of its own, background included, and runs
in its own translucent task, so the band sits over whatever the wearer was
looking at rather than over a black screen (glasses hub 1.5.0; 1.4.13 and
1.4.14 drew the activity black). If that band goes away while the field stays
open, the field returns to view after about 1.5 s unless the plugin has hidden
it by then.

A bare card — a title and nothing else: no subtitle, footer, rows or field —
steps aside the same way from glasses hub 1.5.0 while a band owned by the same
plugin is visible, which lets a plugin keep its session open under its band
without covering the screen (Assistant does after the assist button). It comes
back into view about 1.5 s after that band goes, unless the plugin has hidden
it by then.

The wearer's answer comes back once, glasses to phone, on
`/surface/text-committed`:

```json
{ "surfaceId": "relay:reply", "cancelled": false, "text": "On my way" }
```

`cancelled` is `true` when the wearer backed out (Back); `text` is present
only when `cancelled` is `false`, and is silently clamped to 512 UTF-16 code
units if the wearer's input ran longer. The glasses hub stamps the owner as
`ownerPluginId`; the phone checks it against the plugin that currently holds
the foreground slot and delivers with the authenticated `pluginId`, following
the same owner-lookup-then-deliver pattern as `/notice/action` and
`/ink/event`. A `show` the phone rejects after the Binder call already
returned — `SURFACE_BUSY`, another plugin holding the slot — is answered on
`/error` with `{code, forId, pluginId}`, so the SDK can hand the rejection
back to the session that sent it. A
`show`/`update` that replaces the card — including one that arrives while the
field is still open — replaces it before any pending commit for the old field
is delivered; a plugin MUST bind a commit to the identity of whatever it
opened the field for rather than assuming it still refers to the plugin's own
idea of "current".

## Ink surface protocol v1

Ink is a foreground surface that shares the ordinary surface owner's single
slot but has a distinct signer-bound `ink_surface` plugin grant. `surfaces`
does not authorize Ink, and `ink_surface` does not authorize cards, notices,
pins, activities, or images. A plugin uses local ids matching
`[A-Za-z0-9][A-Za-z0-9._-]{0,63}`; the phone injects the authenticated plugin id
and rewrites the wire id to `<pluginId>:<localSurfaceId>`.

The plugin-facing JSON paths are:

- `/ink/show`: `{surfaceId,page,data?,handlesBack}`. `page` is UTF-8 `.ink`
  source, `data` is an optional JSON object, and `handlesBack` defaults false.
- `/ink/update`: `{surfaceId,data}`. `data` is a set-data-style patch whose keys
  may be paths such as `metrics[0].value`.
- `/ink/hide`: `{surfaceId}`. Hiding a missing/already-closing session is
  idempotent.
- `/ink/event`: phone-to-owner direct events. This path is owner-scoped and
  direct-reply routed; it is not declared in plugin receive prefixes.

External plugins SHOULD use `NexusInkSurfaceSession`, not construct these
payloads. The phone compiles every show on one dedicated Ink thread. It sends
the glasses an ordinary `/surface/show` with `kind:"ink"` and
`ink.document` containing the validated `INK_DOC_V1` wire JSON. Updates apply
to the phone-owned `InkSession` and become `/surface/update` with
`ink.patch`; a glasses `resync` event causes a full document update, rate
limited to one per second. Hide becomes `/surface/hide`. This separation keeps
authored source and mutable compiler state off the glasses.

Ink shares `ForegroundSurfacePathPolicy` with `/surface/show` and
`/surface/update`. A show/update from a non-owner while another plugin owns the
foreground returns a typed `SURFACE_BUSY` problem. A successful show replaces
any other Ink session; the previous owner receives `closed` with reason
`replaced`. Link loss clears compiler sessions and closes them with `link_lost`.

`/ink/event` payloads carry the plugin-local `surfaceId`, authenticated
`pluginId`, and one type:

| Type | Additional fields | Meaning |
|---|---|---|
| `ready` | — | Initial document or a full resync is attached on the glasses |
| `action` | `actionId`, `dataset` | The wearer activated a `bindtap`/`catchtap` node; `data-*` values form the dataset |
| `closed` | `reason` | Session ended; reason is `user`, `plugin`, `replaced`, `link_lost`, or `renderer_error` |
| `error` | `problems[]` | Compiler, policy, transport, or renderer rejection; each problem has `code`, `message`, `severity`, and optional location/feature |

`resync` is glasses-to-phone only and never forwarded to the plugin. Action,
ready, closed, and error events are delivered only to the verified live owner.
Binary `/ink/*` commands and events are rejected.

An Ink SFC contains one JSON `<script def>` block, one `<page>`, and an optional
`<style>`. `<script setup>` and all executable scripts are rejected. V1 accepts
bounded interpolation/expressions, conditionals, `wx:for`, class selectors,
flex/box/text styles, transforms/transitions, `rpx`/percent units, tap actions,
and the native components `view`, `text`, `scroll-view`, `chart`, `progress`,
inline-JSON `lottie-view`, and declarative `nx-canvas`. `image` currently
projects a placeholder reference; the public session has no asset-transfer
field. There is no WebView, URL load, page-side network, or arbitrary code
execution.

The rejecting budgets are 32 KiB authored page, 16 KiB merged data or update
patch, 64 KiB compiled document, 64 KiB render patch, 256 nodes, render depth
32, 1,024 patch changes, four chart series with 256 points per series, 512
canvas commands at most 30 fps, and 32 KiB inline Lottie JSON. The revisioned
wire decoder additionally rejects unknown fields, document-id mismatches,
non-monotonic revisions, malformed datasets, and out-of-matrix components,
attributes, selectors, styles, or expressions with typed `INK_*` problems.

## Pin protocol v1

Pins are a separate persistent text surface, not part of the active
`/surface/*` lifecycle. A plugin sends `/pin/show` to upsert the single global
pin slot and `/pin/hide` to clear it. Pins reuse the existing `surfaces` grant;
there is no pin descriptor capability and the plugin API version remains 3.

The plugin sends local `surfaceId` `pin`. The phone hub injects
`ownerPluginId`, rewrites the wire id to `<pluginId>:pin`, and assigns a
monotonic sequence:

```json
{
  "surfaceId": "rides:pin",
  "ownerPluginId": "rides",
  "seq": 7,
  "kind": "pin",
  "title": "AB-123-CD",
  "lines": ["Grey Toyota Prius"],
  "position": "top-right",
  "ttlMs": 1800000
}
```

`size` is optional and is one of `small` or `medium`; `small` is the default and
is what a payload without the field has always meant. The tier sets every text
cap: `small` allows a 24-character title and up to two lines of 28 characters,
`medium` a 28-character title and up to three lines of 32 characters. Every cap
is measured after trimming, and a payload that exceeds its tier is rejected
rather than truncated.

`title` is optional. `lines` is an optional array whose entries are either a
plain string or an object `{"text": "…", "emphasis": "bright" | "dim"}`, the
same string-or-object shape card rows use. Omitted emphasis keeps the default
tone: the title renders in the bright phosphor colour and lines render muted.
`bright` promotes a line to the title colour, `dim` states the muted tone
explicitly, and the title is always bright. At least one title or line must be
non-empty. `position` is optional and is one of `top-left`, `top-right`,
`bottom-left`, or `bottom-right`; `top-right` is the default. `ttlMs` is
optional and is clamped to `1,000..86,400,000`; omission means 30 minutes, and
the hub writes that default onto the normalized payload so the glasses-side
timer never has to know it. The glasses drop stale or duplicate `seq` values
and defensively ellipsize every rendered row.

The hub normalizes an accepted pin before forwarding it: trimmed text, the
resolved `position`, `size` only when it is not `small`, and each line back to a
plain string unless it carries an emphasis. A medium pin therefore looks like:

```json
{
  "surfaceId": "transit:pin",
  "ownerPluginId": "transit",
  "seq": 8,
  "kind": "pin",
  "size": "medium",
  "title": "Bus 42 · Central",
  "lines": [
    { "text": "arrives in 4 min", "emphasis": "bright" },
    "then 11 min · 26 min",
    { "text": "platform 2", "emphasis": "dim" }
  ],
  "position": "top-right"
}
```

The slot is last-writer-wins across plugins. A show may replace another
plugin's pin without an eviction callback. Hide is honored only for the current
owner; another plugin's hide is logged and ignored without an error. The pin
survives surface replacement/hide, launcher changes, foreground native apps,
and its owner disconnecting from the bus — a background plugin is expected to
push a pin and go dormant again. It is cleared by an owner hide, replacement,
TTL expiry, or the owner losing its grant (revoked or uninstalled). The phone
hub owns canonical state, tracks the TTL deadline, sends a synthetic hide for
expiry/revocation while linked, and resends the active complete pin after a
valid glasses capability re-announcement.

The glasses render the pin in a small independent, non-focusable and
non-touchable accessibility-overlay window above fullscreen surface and
launcher windows. A `small` pin uses a 13sp title over 11sp lines and never
exceeds 45% of the screen width; a `medium` pin uses 15sp over 12sp with three
line slots and never exceeds 60%. It never wakes or keeps the display on. An
active camera overlay temporarily hides the pin and detaching the camera
overlay restores it.

Stable pin errors returned on `/error` are:

- `INVALID_PIN`: field shape, local id, per-tier text cap, or enum validation
  (`position`, `size`, `emphasis`) failed.
- `PIN_RATE_LIMITED`: a plugin's previous accepted show was less than 500 ms ago.
- `CAPABILITY_NOT_AVAILABLE`: pin v1 was never announced by these glasses. Not
  returned merely because the link is down — a show sent while the glasses are
  asleep is accepted and delivered on the next announce.

Timed-line anchor:

```json
{
  "positionMs": 62840,
  "playing": true,
  "sentAtElapsedRealtime": 123456789
}
```

The phone sends a full timed-lines surface for the current track, then only re-sends
an anchor on play, pause, seek, track change, or active-line change. The glasses hub
advances highlighting locally from the last accepted anchor using its own monotonic
clock, while line-boundary anchors correct residual transport delay without
retransmitting the full script.

Media surface v1:

```json
{
  "surfaceId": "media",
  "kind": "media",
  "mediaVersion": 1,
  "contentKey": "5d94a53f3a8e6d1b",
  "title": "MEDIA DECK",
  "subtitle": "SPOTIFY",
  "mediaTitle": "Track title",
  "mediaArtist": "Artist",
  "mediaAlbum": "Album",
  "artwork": {
    "encoding": "mono1",
    "width": 96,
    "height": 96,
    "hash": "38c8c4b94c44f7ba",
    "data": "<base64 packed bits>"
  },
  "anchor": {
    "positionMs": 62840,
    "durationMs": 241000,
    "playing": true,
    "playbackSpeed": 1.0,
    "sentAtElapsedRealtime": 123456789
  }
}
```

When the image-surface capability is available, the `artwork` object instead describes
the compressed body carried only in `BusEnvelope.binary`:

```json
"artwork": {
  "encoding": "binary",
  "mimeType": "image/jpeg",
  "pixelWidth": 256,
  "pixelHeight": 256,
  "sha256": "64-lowercase-hex-characters"
}
```

`encoding` is exactly `binary`; `mimeType` is `image/jpeg` or `image/png`; both
decoded edges are in `1..256`; and `sha256` covers the compressed envelope body.
The body is required, non-empty, and at most 65,536 bytes. The hub applies the same
signature, decoded-dimension, hash, capability, and per-surface 150 ms rate-limit
checks as an image surface before forwarding. `mediaVersion` remains `1`, and
receivers ignore unknown fields.

`mono1` is row-major, most-significant bit first; set bits render in Nexus phosphor
and unset bits stay transparent. Renderers accept at most 192 x 192 and require the
decoded byte count to equal `ceil(width * height / 8)`. Media Deck emits 96 x 96
(1,152 raw bytes). Clients without the image capability emit this exact legacy shape;
binary-capable clients scale the longest artwork edge to at most 256 pixels, re-encode
JPEG under the binary cap, and omit artwork if it cannot fit.

After the complete surface, the plugin sends anchor-only updates on play, pause, seek,
or track state changes. Glasses animate the progress bar from their local monotonic
clock. Swipe aliases select previous/next, tap aliases toggle play/pause, and BACK
hides the surface. Phone-side metadata and artwork MUST NOT be written to production
logs.

Launcher list payload:

```json
{
  "plugins": [
    { "id": "lyrics", "displayName": "Lyrics" }
  ]
}
```

Launcher open payload:

```json
{ "pluginId": "lyrics" }
```

Surface input payload:

```json
{
  "surfaceId": "lyrics",
  "keyCode": 23,
  "action": 0
}
```

The back key hides the surface locally on glasses and is still reported to the phone
as `/surface/input` so the active plugin can close its own state.

For a `reader`, the hub owns reader scrolling; plugins receive ENTER (including
the DPAD_CENTER confirmation alias) and BACK only. DPAD directions and
MEDIA_NEXT/MEDIA_PREVIOUS scroll by a renderer-defined viewport step and are
consumed on the glasses instead of producing `/surface/input` events.

## Notice protocol v1

A notice is a transient band across the top of the wearer's view: one
real-world event, briefly, and then gone. It is one of four HUD kinds, and the
boundaries between them are the point.

- **activity** — an ongoing process the wearer follows.
- **notice** — a discrete event needing attention or a response.
- **surface** — an engaged interaction the wearer is driving.
- **pin** — a trivial static fact that just needs to stay put.

If there is a state machine behind a persistent value, use an activity rather
than repeatedly replacing a pin.

Notices reuse the `surfaces` grant; there is no notice capability and the
plugin API version remains 3. Glasses announce support with feature bit 64
(`NOTICE_SURFACE`) and `noticeSurfaceVersion`, which is **5**: v1 was the
single-page band, v2 paged it and gave it an image, v3 added structured
`lines`, v4 increased the reading budgets, and v5 binds interactions to their
notice and question. Both hubs gate the tier on an exact match, so a pair speaking a
different version declines the capability outright and the plugin hears
`CAPABILITY_NOT_AVAILABLE` — which it can act on — instead of having its band
accepted and then silently dropped.

### Paths

Phone to glasses:

- `/notice/show` — shows or replaces the band. Full state every time. It is
  the only notice path that may carry a binary frame, and only when the payload
  describes a valid JPEG or PNG.
- `/notice/update` — refreshes the visible band. Fields present replace their
  value; fields absent keep it; a field sent empty clears it. Honored only for
  the plugin that owns the slot and only while a band is actually visible,
  otherwise ignored with a log rather than an error — an update racing a
  deadline that fired a frame earlier is ordinary. Updates are always
  text-only; a binary frame is `INVALID_NOTICE`. `wakeDisplay` and `backdrop`
  are show-only; supplying either on an update is also `INVALID_NOTICE` and is
  logged by the hub.

  **The phone relays the owner's validated patch**, stamped with the hub's own
  fields — the wire `surfaceId` `<pluginId>:notice`, `localSurfaceId`,
  `ownerPluginId`, `noticeInstanceId`, `noticeQuestionId`, and a fresh `seq` — rather than re-serialising its canonical
  state. Absent-versus-present is therefore end-to-end: what the owner left out
  is what the glasses leave alone, and what the owner sent empty is what the
  glasses clear. Re-serialising could not express a clear at all, because full
  state omits an empty footer, a false flag, and an empty row, and an absent key
  on a patch means "leave it". The phone still validates first and still rejects
  an invalid patch before anything travels; authority did not move, only the
  shape of what it forwards.
- `/notice/hide` — clears it. Owner only.

Glasses to phone to plugin:

- `/notice/input` — `{noticeId, noticeInstanceId, noticeQuestionId, keyCode, action}`. The single confirming
  gesture, sent only by a band that carries no actions, and **at most once per
  question**.
- `/notice/action` — `{noticeId, noticeInstanceId, noticeQuestionId, id}`, where `id` is the selected action's
  plugin-supplied identifier. Sent instead of `/notice/input` whenever the band
  carries actions, and **at most once per question**.

- `/notice/closed` — `{noticeId, noticeInstanceId, noticeQuestionId, reason}` with `reason` in
  `user | timeout | owner | replaced | disconnect`. The phone emits an
  owner-scoped close for an owner hide, an accepted glasses close, or replacement
  by another owner. A same-owner re-show supersedes the previous instance
  without a separate replacement callback. Not delivered when the owner is
  what disappeared. The SDK's current-question filter below can discard a close
  already queued for an older question; this is not an exactly-once callback
  guarantee for every `showNotice()` call.

Both replies go through the same gate on the phone hub: the notice must be the
one it currently holds, it must actually have asked for a gesture, and it only
answers once — an action id it never offered, a pick that raced a replacement,
and a second reply of either kind are all refused. The refusals log distinct
reasons, `not_current` and `already_answered`, because they mean different
things.

`noticeId` identifies the owner's fixed slot, not a particular message. The
phone generates fresh opaque `noticeInstanceId` and `noticeQuestionId` tokens
for each accepted show. An accepted rearming update keeps the instance and
replaces the question token; a presentation-only update keeps both. Tokens are
bounded strings of 1–64 ASCII letters, digits, `_`, or `-`. They are independent
of the per-frame `seq`, so a text refresh does not invalidate an in-flight reply.
Plugins cannot choose the trusted hub identities. Missing, malformed, or stale
identities in glasses callbacks are rejected before taking an answer or
clearing the phone's notice state. A patch
for another instance cannot update the band when its preceding show was lost.
Deferred image work and input retain the identity they were created for.
An authoritative phone-to-glasses hide is ordered by the hub's global `seq`:
a newer hide clears the visible band even if its instance is older because an
intervening show failed to arrive or decode. A stale hide cannot clear a newer
show or cancel its pending image decode.

The SDK also supplies an optional opaque `noticeClientToken` on show/update.
This is callback correlation, never authority: the phone stores it against the
authenticated owner and uses the stored value, not a glasses-supplied token,
in owner callbacks. This token stays on the phone and is not forwarded to the
glasses. Registration advertises `noticeInteractionVersion: 1`.
The updated SDK drops callbacks for an older local question before invoking the
unchanged plugin hooks. Plugins built against an older SDK retain their callback
API, but must be rebuilt to gain this last protection against queued callbacks.
With an older phone hub, the new SDK retains legacy callback behavior; it does
not claim interaction protection without the registration marker.

For example, `hideNotice()` followed immediately by `showNotice()` establishes
a new local question before the first owner's close may arrive. The SDK drops
that old `onNoticeClosed(OWNER)` instead of letting it tear down the new notice.
A rearming update or a fresh registration can likewise retire queued callbacks.
Plugins must release superseded local resources when replacing that context,
without waiting for one close callback per previous show. A link-state change
alone does not retire the question: losing SPP can leave the band live over CXR.

When the glasses transport reports a send failure after a tap, the band shows
`Delivery not confirmed` and keeps that answer spent. A partial write may already
have delivered it, so it is not automatically replayed or rearmed. A successful
transport return is not an application acknowledgement. This contract adds no
generic reliable-delivery layer or durable retry queue.

Notice traffic coming back is **owner-scoped**: the hub delivers it only to the
plugin named by `pluginId` in the payload, so nothing else subscribed to the
path learns that this plugin had a banner dismissed.

The plugin sends local `surfaceId` `notice`; the phone hub injects
`ownerPluginId` and rewrites the id to `<pluginId>:notice`, exactly as it does
for pins.

### Payload

```json
{
  "surfaceId": "relay:notice",
  "ownerPluginId": "relay",
  "seq": 12,
  "kind": "notice",
  "title": "Marie",
  "body": "On my way, ten minutes out.",
  "footer": "scroll to choose · back to dismiss",
  "interactive": true,
  "actions": [
    {"id": "reply", "glyph": "phone", "label": "Reply"},
    {"id": "later", "glyph": "timer", "label": "Later"}
  ],
  "ttlMs": 8000,
  "wakeDisplay": true,
  "backdrop": true
}
```

The alternate structured body keeps one event's parts distinct. It never
appears alongside `body`:

```json
{
  "surfaceId": "relay:notice",
  "ownerPluginId": "relay",
  "seq": 13,
  "kind": "notice",
  "title": "Mika",
  "lines": [
    "Can you check the build when you have a minute?",
    "I added a second message to exercise thread extraction.",
    "Reply from the glasses when you are ready."
  ]
}
```

The same band carrying a picture instead of a question. Note what is absent:
an image notice asks nothing, so it offers no actions and its body is free to
run long enough to page.

```json
{
  "surfaceId": "relay:notice",
  "ownerPluginId": "relay",
  "seq": 14,
  "kind": "notice",
  "title": "Marie",
  "body": "Look at the view from the hotel window this morning.",
  "footer": "back to dismiss",
  "imageVersion": 1,
  "contentKey": "message-photo-12",
  "mimeType": "image/jpeg",
  "pixelWidth": 480,
  "pixelHeight": 160,
  "sha256": "64 lowercase hex characters"
}
```

- `title` optional, 32 chars after trim. `body` optional, 1024. `lines`
  optional, at most 16 strings. `footer` optional, 40. At least one of title,
  body, or lines must survive normalization. `body` and `lines` are mutually
  exclusive on both show and update; supplying both is `INVALID_NOTICE`.
- Newlines in the body collapse to spaces. The renderer wraps; a plugin does
  not lay the band out by hand.
- Every lines entry is trimmed and has its own newlines collapsed to spaces;
  normalized empty entries are dropped. The remaining text plus one separator
  per line must fit the same 1024-character body budget. More than 16 input
  entries is rejected before empty entries are dropped. The array is the only
  supported way to request a hard break: the renderer breaks between entries,
  then wraps overflow at the same left edge with no marker or indent.
- `interactive` optional, default false.
- `wakeDisplay` optional boolean, default false. It is honored only on
  `/notice/show` and omitted from normalized payloads when false.
- `backdrop` optional boolean, default false. It is honored only on
  `/notice/show` and omitted from normalized payloads when false. When true,
  an opaque black scrim hides the rest of the glasses display behind the band.
- `actions` optional and **omitted entirely when empty**. At most three, and a
  fourth is rejected rather than dropped. Every action has nonblank `id`,
  `glyph`, and `label`, with the same rules as an activity's: the glyph name is
  shape-validated, not membership-checked, so a name from a newer platform
  degrades to `dot` on an older one, and there is no numeric cap on an id or
  label beyond nonblank and the three-action limit.
- `ttlMs` optional. When absent, the hub computes `2000 ms + 45 ms` per
  normalized title/body/footer character and clamps the result to
  `[4000, 45000]`. An explicit value is clamped to `[2000, 45000]`. Every
  accepted show or update restarts the ordinary countdown.
- Image metadata is optional and uses the image-surface fields shown above.
  The binary frame is required when they are present. JPEG and PNG are
  accepted up to 64 KiB, each decoded edge is at most 512 px, and the total
  decoded area is at most 512 x 512. Signature, dimensions, and SHA-256 must
  agree with the frame. A sender should aim near 480 x 160. An update preserves
  the current image; replacing or removing it requires a fresh show.

A notice that offers no actions sends no `actions` key. That is the
compatibility rule, not an optimisation: every band written before actions
existed serialises exactly as it did, and a hub or SDK that predates them sees
nothing new. It is also the one place the notice deliberately departs from the
activity payload, which always sends its array.

`/notice/update` may replace the whole row by sending `actions`; leaving the key
out keeps the current row, and an empty array clears it. The wearer's selection
follows its action id across a replacement, so a plugin reordering its answers
does not move the wearer's finger onto a different one. When the selected id is
gone the selection falls back to the first action.

`/notice/update` also keeps body and lines as alternate representations. A
`lines` field replaces and clears the current body, including when normalization
drops every entry; a `body` field replaces and clears the current lines. An
absent key keeps the current representation. The normalized patch, including an
empty lines array, is relayed as sent so those replacement semantics survive the
phone hop.

**By default, an update that carries the `actions` key or the `interactive` key is a new
question** and reopens the band for another answer; one that carries neither is
the owner driving an already-answered band as a display and does not. Clearing
either — an empty array, or `interactive: false` — resets the flag as well:
there is then nothing left to answer, and a flag left set would only be
inherited by whatever the owner asks next.

An update may explicitly set `rearm: false` for presentation changes such as a
countdown action label. This preserves the question identity and answered state.
It must preserve the ordered action ids and the interactive flag; changing
either is `INVALID_NOTICE`. `rearm` is a strict boolean, update-only field.
Omitting it or setting it to true retains the default rule above. `rearm: true`
without an `actions` or `interactive` field does not itself ask a new question.

Because the phone relays the owner's patch rather than re-serialising its state,
this falls out rather than needing enforcement: a text-only update simply does
not carry `actions` or `interactive`, so there is nothing there to reopen the
question with. An earlier build re-serialised full state and had to strip both
fields by hand to stop an ordinary text update putting an answered question back
in front of the wearer.

Actions buy the band nothing else. They do not extend the TTL, they do not
touch the 90 s absolute lifetime, and they do not change what BACK does.

**A band pages unless its row needs the directions to choose along.** Forward
and backward step a row of two or more, and such a notice draws a single page.
With one action or none there is nothing to step along, so the directions turn
pages while the tap still answers and BACK still dismisses — a long message
worth exactly one reply is both readable and answerable. No gesture ever
carries two meanings, which is the rule this serves.

### Two limits that are not the TTL

**An absolute lifetime of 90 s** from the first accepted show. Because every
update restarts the TTL — which is what keeps a band alive while someone
dictates into it — a plugin could otherwise hold a banner in the wearer's eye
forever by updating it.

The first real page turn ends both that lifetime and the TTL. The glasses enter
an engaged reading state with one 30 s inactivity timeout, restarted by every
page gesture including a gesture held at the first or last page. BACK, thirty
seconds without a gesture, or another notice taking the tier ends engagement.
The phone does not run a competing notice timer: page count and engagement
exist only on the glasses, where the text was measured.

**Five accepted messages per second per plugin**, shared between show and
update so the budget cannot be dodged by alternating. Sized so a transcript can
refresh a body a few times a second without any plugin driving the renderer.

### Errors

- `INVALID_NOTICE` — shape, id, cap, image, or enum validation failed. A fourth
  action, a blank action id or label, a malformed action glyph name, and an
  `actions` value that is not an array all land here, as do an invalid image
  frame and any binary frame on update or hide.
- `NOTICE_RATE_LIMITED` — over the per-second budget.
- `CAPABILITY_NOT_AVAILABLE` — notice v1 was not announced, or the glasses
  cannot be reached.

That last one is a real difference from pins. **A notice is never held for a
link that is down.** A pin is a standing fact and is worth delivering late; a
notice is a moment, and one delivered thirty seconds after the event is a lie
about the present. The plugin is told and decides for itself.

### Rendering

Geometry is platform-owned; a plugin sends content, never layout. Top band,
92% of screen width, pure black with the hairline border — the additive optics
emit nothing for black, so the fill reads as transparent and only the border
and content light up. The band is capped at 65% of screen height.

The renderer measures the complete normalized body representation once with the
real `StaticLayout`, width, typeface, and text size. A body string enters that
path unchanged; structured lines enter it with one hard break between entries.
Eight measured lines form a page; the controller owns the current page and the
renderer draws that exact line window. There is no scroll offset and no
upstream page calculation. A multi-page footer draws the plugin footer at the
start and muted platform text such as `2/4` at the end. One page adds no
indicator and no extra row.

An image is full content width below the title, aspect-preserved and capped at
150 physical pixels high. It appears on page one only, where the body window is
three lines; later pages recover all eight lines. Decode uses the same RGB-565
worker path as image surfaces and never runs on the main thread. Text and image
are published together only after decode succeeds.

Actions render as a row of glyph-and-label chips under the footer, the selected
one outlined in phosphor. It is the same row the activity panel draws, from the
same view: one affordance, drawn once, so the wearer learns it once.

**The row leaves the band the moment it is answered.** The question has been
answered, so the choices have no reason to stay in the wearer's eye, and what
remains is whatever text the band is carrying — an inert display the owner can
keep updating until it expires.

The band arrives and leaves through the shared motion layer (plan 013) rather
than blinking into place.

By default the band is superimposed over whatever is already on screen. A show
with `backdrop: true` fades the platform's opaque black scrim with the band and
hides everything behind it until that notice leaves or is replaced.

The window is never focusable and never touchable, and it never keeps the
screen on. A show with `wakeDisplay: true` may wake a dark display through the
global policy below. Updates and hides never wake it.

### Input claim

While a notice that expects input is visible, and only then. A notice expects
input when `interactive` is true **or** it carries actions: offering answers is
already asking for one, so a plugin shipping a choice does not also have to set
the flag.

- **Confirm** — ENTER or centre, meaning the firmware's *classification* of a
  touch and never the raw contact that opens one — is claimed and forwarded to
  the owner once: as `/notice/action` carrying the selected action's id when
  the band has a row, and as `/notice/input` when it does not. Every touch
  begins with a `KEYCODE_NOTIFICATION` contact and is only classified 300-500 ms
  later, so accepting that contact made the *start of a swipe* answer the band.
  A band is answered once and cannot take it back, which is why it waits for the
  verdict where a surface does not. Both are
  owner-scoped like `/notice/closed`, and both spend the band's one answer; see
  below. This works with no surface open, which is the capability the tier
  adds: until now every input route in the glasses hub was gated on an active
  surface, so a dormant plugin could be shown but never answered.
- **Forward and backward** — touchpad swipe or ring scroll — move the selection
  along an action row, wrapping at both ends, or replace the body with the
  previous/next measured page. They are claimed only while the band has **two
  or more** live actions — a row of one has nothing to step along — or is
  pageable. Which of the two they do follows the same test: a pageable band
  turns pages, anything else moves the selection. A plain one-page notice
  claims no direction, so every swipe keeps reaching the surface, activity, or
  launcher underneath.
  Page indices clamp at the ends; once engaged, a held-end gesture still
  restarts inactivity. The swipe-pair dedupe is the one the rest of the hub
  uses, because the hardware emits each direction twice and one step must not
  travel two.
- **BACK always dismisses**, platform-side, and is never forwarded. There is no
  `handlesBack` for notices and there never will be: a plugin must not be able
  to hold the wearer inside a banner, and giving a band answers does not change
  that. It runs ahead of the surface for the same reason. A double tap on the
  ring means the same.
- **Everything else passes through unchanged** — the launcher gesture, every
  other key. A band claims the gestures it can act on, not the glasses. The
  DOWN/UP bookkeeping that consumes an orphaned UP applies here too, because a
  notice routinely expires between the two halves of a press.

### One question, one answer

**A notice takes exactly one answer, of either kind.** Measured on device, two
temple taps 188 ms apart fired the same reply twice; for a messaging plugin
that is two messages sent. So the first confirm answers the band — firing
`/notice/action` when it has a row, `/notice/input` when it does not — and from
then on:

- the row, if there was one, leaves the band and the band becomes an inert
  display;
- forward and backward stop being claimed;
- confirm stops being claimed and **fires nothing at all** — not another
  action, and not `/notice/input` either, even when `interactive` is still
  true. Taps and swipes fall through beneath it exactly as they do beneath a
  plain banner.

**This changed behaviour that shipped in 1.0.46.** A band with
`interactive: true` used to fire `/notice/input` on every confirm for as long
as it was visible; it now fires on the first one only. The rule is the same one
the action row needed, and a question that could be answered twice was the same
bug whichever way it was asked.

The glasses hold the flag and the phone hub holds it too. That is deliberate
rather than redundant: the thing being defended against is a race, and a race
is precisely what survives one side losing its state.

Asking again means sending a new question — a `/notice/update` carrying
`actions` or `interactive`, or a fresh `/notice/show`. Answering changes nothing
about the band's life: the TTL and the 90 s absolute lifetime run exactly as
they would have.

A notice with actions still dies on its TTL. There is no hold-open rule, no
scrolling inside the band, and no text entry: a notice is a question with a
short life, not a menu. Anything the wearer needs to browse is a surface.

### Destinations, event keys and withdrawal (launcher bundle)

Between hubs that negotiated the launcher bundle, a `/notice/show` may carry
three more fields. They are show-only: an update carrying one is
`INVALID_NOTICE`. A phone strips them before forwarding to glasses without the
bundle, and the SDK drops them itself when the bundle is not negotiated.

- `destination` — `{pageId, params?}`: one of the owner's own provider pages,
  params within 2,048 bytes, checked against the authenticated owner on the
  phone.
- `eventKey` — the owner's opaque id for this event: printable ASCII without
  spaces, at most 128 characters.
- `conversation` — `true` when the event is a message in the thread at
  `destination`; it then needs both `destination` and `eventKey`. A
  conversation provider uses the same value for `eventKey` and for that page's
  `threadKey`.

`/notice/withdraw` (plugin to phone, `surfaces`, owner-stamped) carries
`{surfaceId: "notice", eventKey}`: the event is no longer on the phone. The phone
stamps the owner and forwards `{ownerPluginId, eventKey}` to the glasses, which
mark the matching history entries withdrawn and withdraw reply authority for
that thread. It is not proof that anything was read or delivered.

`/notice/forget` (plugin to phone, `surfaces`, owner-stamped) carries only
`{surfaceId: "notice"}`: the user told the owner to stop keeping what it showed
(a source turned off, the plugin switched off, its own access revoked). The
phone handles it exactly like a revoked owner, with `/core/notice/purge` for the
authenticated owner: the obligation is coalesced per owner and kept in its
durable purge ledger across a link loss and its own restart. Past the shared
notice budget it is still kept and sent once the budget's one-second window has
passed, and always before any newer `/notice/show` from that owner, so it never
erases a later event: a show whose owner still owes a purge that cannot be sent
now is refused with `capability_not_available`, as for a link that is down, and a
show the owner's budget refuses leaves a deferred purge to its drain. Once the obligation is on disk the phone answers the
sender alone with `/notice/forget/accepted` `{pluginId, forId}` (owner-scoped,
delivered without a receive prefix); only then may the plugin stop keeping the
request. A plugin can never name another owner, and nothing in it identifies an
event.
`/core/notice/purge` `{ownerPluginId}` (phone to glasses only) removes every
history entry of that owner on revoke, disable, uninstall or a signer change.
The phone keeps, by owner id only, the owners whose notices reached a history
and the purges it has not delivered, across its own restarts; at startup and on
every package or grant change it purges each of those owners that is no longer
an approved surfaces owner, and an undelivered purge goes at the next announce.

## Activity protocol v1

An activity is a structured, live description of an ongoing real-world process:
a route, delivery, ride, workout, or timer. The plugin declares what is
happening; the glasses hub chooses how prominently to present it. Plugins cannot
supply a layout, image, animation, color, timing, form factor, or presentation.

Use the four HUD kinds this way:

- **activity** — an ongoing process the wearer follows.
- **notice** — a discrete event needing attention or a response.
- **surface** — an engaged interaction the wearer is driving.
- **pin** — a trivial static fact that just needs to stay put.

Activities reuse the `surfaces` grant and plugin API version 3. There is no
activity descriptor capability or grant UI. Glasses announce support with
feature bit 128 (`ACTIVITY_SURFACE`, `1 shl 7`) and
`activitySurfaceVersion: 1`. A plugin connected to a hub that did not announce
activity v1 receives `CAPABILITY_NOT_AVAILABLE`; the hub does not send traffic
that the old glasses cannot understand.

### Paths and ownership

Phone to glasses:

- `/activity/start` — starts the owner's activity, or replaces its current
  state. It carries full state.
- `/activity/update` — patches an existing activity. It is owner-only.
- `/activity/end` — ends an existing activity. It is owner-only.

Glasses to phone to the owning plugin:

- `/activity/action` — `{activityId, id}`, where `id` is the selected action's
  plugin-supplied identifier. Between hubs that negotiated the launcher bundle
  it is a command instead: see "Interactive activities" below.
- `/activity/closed` — `{activityId, reason}`, where `reason` is one of
  `owner | replaced | disconnect | max-duration`.

Plugin to phone, launcher bundle only (`surfaces` grant, owner-stamped like a
start; see "Interactive activities"):

- `/activity/result` — the outcome of one command.
- `/activity/geometry` and `/activity/heading` — route geometry and compass
  heading for the owner's activity, forwarded to negotiated glasses.

Returned activity traffic is owner-scoped, like notice input: the phone hub
delivers it only to the activity owner. The plugin uses the local surface ID
`activity`; after principal and grant checks, the phone hub injects
`ownerPluginId`, rewrites the wire ID to `<pluginId>:activity`, and assigns a
monotonic `seq`. A plugin cannot supply a trusted owner, global ID, or sequence.

### Payload

A normalized start payload on the phone-to-glasses wire is:

```json
{
  "surfaceId": "maps:activity",
  "ownerPluginId": "maps",
  "seq": 31,
  "kind": "activity",
  "glyph": "turn-left",
  "primary": "300 m",
  "secondary": "Rue de la Paix",
  "progress": 42,
  "eta": "12:41",
  "detail": ["then right on Av. de l'Opera"],
  "actions": [
    {"id": "mute", "glyph": "pause", "label": "Mute"}
  ],
  "wakeDisplay": true
}
```

Payload caps are checked after trimming. Violations are rejected, not
truncated:

- `glyph` is required and must be a well-formed glyph name. It may name a
  platform glyph or one registered by the plugin. The set is open and additive:
  an unknown but well-formed name renders as `dot` rather than being rejected.
  A plugin supplies geometry only through the existing custom-glyph contract,
  never an activity image.
- `primary` is required and is at most 12 characters.
- `secondary` is optional and is at most 28 characters.
- `progress` is optional. It is an integer from 0 through 100, or the string
  `"indeterminate"`. Absence means no progress affordance.
- `eta` is optional and is at most 8 characters.
- `detail` is optional and contains at most two strings, each at most 32
  characters.
- `actions` is optional and contains at most three actions. Every action has
  nonblank `id`, `glyph`, and `label` fields. Plugins must choose action glyphs
  from the shared platform vocabulary; the wire validates name shape so a
  well-formed glyph added by a newer platform can still degrade to `dot` on an
  older one. Activity v1 deliberately adds no numeric length cap to an action
  ID or label beyond the nonblank requirement and the three-action limit.
- `maxDurationMs` is optional on `/activity/start` and is clamped to
  `[60_000, 43_200_000]`. Absence means the activity has no deadline.
- `wakeDisplay` is an optional boolean on `/activity/start`, default false. It
  is stored with the activity and omitted when false.

`/activity/update` has patch semantics: a present field replaces its value, an
absent field keeps the current value, and JSON `null` clears an optional scalar.
JSON `null` or an empty `detail` or `actions` array clears that list. `glyph`
and `primary` remain required in the resulting state. The typed SDK sends the complete
mutable activity state on update, including empty lists and explicit nulls for
cleared optional values. It does not change `maxDurationMs`; that safety
deadline belongs to the start.

`significant` is an update-only transient boolean and defaults to false. It
requests attention from the platform policy, not a particular presentation. It
is not stored as activity state and is not replayed after a camera overlay or a
reconnect. When the activity was started with `wakeDisplay: true`, and only
then, a significant update may also ask the global policy to wake a dark
display. A non-significant update never wakes it.

The glasses hub drops a stale or duplicate `seq`. The phone hub accepts at most
four `/activity/update` messages per second per plugin. Start and end are not
charged to that update budget; they retain their validation and ownership
checks.

### Platform presentations

The same activity state can appear in five ways. Chip, panel, and flare are
forms of one island: a single outline, drawn only by the glasses, whose edges
spring from one form's bounds to the next while the content of each form is
revealed inside it. The outgoing content fades out first, so two forms never
show at once. Every transition is glasses-local.

- **chip** — the ambient corner form. Without `measure`: the glyph, as tall as
  the two lines beside it, then `primary` over `secondary`, and nothing under
  them. With `measure`: the medium pin panel view, as described under
  `measure`. Over a pair with the launcher bundle the glasses draw `headline`,
  when sent, in place of `primary` in every form; a title wider than its line
  scrolls to its end after a short hold and back, without changing the
  island's size, and only while the island is shown on a lit display.
- **panel** — the expanded form: large glyph, `primary` at up to 24sp,
  `secondary` at 13sp, trailing `eta`, progress when present, detail at 11sp,
  and the action row. It uses a pure-black background and the shared hairline
  border. `primary` is fitted rather than ellipsized: it shrinks to 20sp beside
  the ETA, and if it still does not fit, the ETA moves to the end of the
  secondary row and `primary` takes the largest size from 24sp down to 16sp
  that fits alone; a headline still too wide at 16sp scrolls. The action row
  never cuts a label: labels show only when every one fits whole, otherwise
  the row is glyphs alone.
- **flare** — a significant update springs the island from its corner into
  the shared notice-band geometry in about 0.4 s, holds for about 3.5 s, and
  folds back into the activity's steady form.
- **pulse** — a minor or throttled update swells the island's outline by a few
  pixels and lets it spring back.
- **hidden** — while the camera overlay is visible.

Presentation selection is a pure hub policy. In priority order:

| Context | `significant` | Flare budget | Collapse state | Result |
|---|---:|---:|---|---|
| Camera overlay visible | either | either | either | hidden |
| Any non-camera context | true | available | either | flare |
| Any non-camera context | true | exhausted | either | pulse |
| Another surface active | false | either | either | pulse |
| Nexus launcher visible | false | either | either | pulse |
| Idle/native home | false | either | running or always expanded | panel |
| Idle/native home | false | either | elapsed | chip |

The panel collapses to its chip after about 10 seconds without activity, unless
the wearer enabled the always-expanded setting. There is at most one flare per
10 seconds per activity. A significant update inside the budget window becomes
a pulse immediately; it is not queued. A camera-hidden update is retained as
state but its flare or pulse is not replayed when the camera disappears.

The renderer owns one fixed full-screen transparent,
`FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE` window. Child views move, resize,
scale, fade, clip, and crossfade inside it. It never animates window layout
parameters, requests focus, claims touch, keeps the screen on, or wakes the
display outside the global wake policy. Activity v1 has no plan-014 glance
layer.

### Activity extras

Extras are optional fields on the same activity object. Glasses that draw them
announce feature bit `4096` (`ACTIVITY_EXTRAS`) and `activityExtrasVersion: 1`
next to the unchanged `activitySurfaceVersion: 1`. The v1 version is not raised
because both hubs match it exactly: a new number would switch activities off
between a new and an old hub. The phone hub exposes bit `4096` to plugins only
while the glasses announced both the v1 tier and extras version 1.

```json
{
  "kind": "activity",
  "glyph": "bus",
  "badge": "38",
  "primary": "3 stops",
  "secondary": "Get off at Luxembourg",
  "progress": 55,
  "track": {"count": 5, "at": 2, "target": 4, "label": "Luxembourg"}
}
```

- `badge` is optional and at most 5 characters: a line or route mark drawn as
  an outlined plate in the glyph's place in the panel and the flare. The chip
  keeps `glyph`, which stays required.
- `measure` is optional and at most 8 characters: a second quantity that
  belongs with `primary`, such as a walk's distance next to its minutes
  ("250 m"). The panel and the flare draw `primary - measure` as one fitted
  value; the chip stacks `measure` under `primary`, beside the glyph, and keeps
  `secondary` on its line below.
- `track` is optional: `count` from 2 through 12, `at` from 0 through
  `count - 1`, `target` from `at` through `count - 1`, and an optional `label`
  of at most 20 characters naming the target. It is drawn as a row of dots
  instead of the progress bar. Plugins should keep sending `progress`, which
  glasses without extras draw.
- `tone` is update-only and transient like `significant`. Its only value is
  `"urgent"`, and it is valid only together with `significant: true`. An urgent
  flare has a bright phosphor outline that beats once the band has arrived; its
  content stays the ordinary band. It has
  its own budget of one per activity per 60 seconds, independent of the
  10-second flare budget, so a time-critical transition is not swallowed by an
  ordinary flare just before it. A throttled urgent update is handled as an
  ordinary significant one. Urgency never changes the wake rules.
- On `/activity/update`, `badge`, `measure`, and `track` follow patch semantics; the typed
  SDK sends explicit nulls when they are cleared. `tone` is never stored or
  replayed.
- Every value is the plugin's last report. The glasses never advance a track,
  tick a countdown, or estimate a value between updates.

Glasses without extras ignore these fields. A phone hub without extras
re-serializes validated v1 content and drops them. Either way the activity
renders as v1; nothing is refused because of an extras field.

### Display wake policy

The glasses hub owns one display-wake budget across all plugins and all kinds.
At most one lock may be acquired in any 5,000 ms window. Surfaces always
request a wake when published; notice shows and significant activity updates
request one only through their start/show-time `wakeDisplay` opt-in. Pins,
notice updates and hides, activity starts and non-significant updates never do.

If the display is already interactive, the request is unnecessary rather than
throttled: no lock is acquired and the budget is unchanged. An admitted wake
uses the existing three-second `SCREEN_BRIGHT_WAKE_LOCK` with
`ACQUIRE_CAUSES_WAKEUP`. The budget is neither visible nor controllable by
plugins.

Waking is not holding. No plugin can ask the platform to keep the display lit
through any tier, and no wake outlives its three-second lock. That is a separate
matter from the screen the hub holds while the wearer is actively looking at it
— an engaged surface, the camera viewfinder, the launcher, the manual pairing
flow — which keep their own `FLAG_KEEP_SCREEN_ON` for as long as the wearer is
there and are not governed by this budget.

### Capacity, corners, and primary selection

Without the launcher bundle, a pair holds at most two activities
(`MAX_ACTIVE_ACTIVITIES`) alongside the existing one pin. The pin keeps its
chosen corner and new activities take free corners. Even with all three
residents, one of the four corners remains unused.

At that capacity, a third start replaces the least-recently-updated
non-primary activity. If there is no non-primary candidate, the oldest started
activity is the deterministic fallback. The replaced owner receives
`/activity/closed` with reason `replaced`. Restarting or updating an existing
owner retains its corner rather than making the HUD jump.

With the launcher bundle the logical collection holds up to eight entries, one
per owner, while the corners still hold two; see "Interactive activities"
below for its admission, eviction and order.

Exactly one activity is primary because only one expanded panel can be shown.
The activity with the latest significant moment is primary. A significant
update is one; the start of a new session is another, so a route started over
playing media goes above it. Starting again a surface that is already resident
(a re-registration, a lost send) keeps the moment it had. A start never flares
or wakes the display. Significant updates affect primary selection even when
their flare is throttled to a pulse or hidden by the camera. Non-primary activities remain chips.

### Actions and input arbitration

Activity islands take no input on either launcher backend: they are passive, and
native apps and surfaces keep every key. A v1 `actions` row is not reachable
from the islands, so a v1 activity's actions are never invoked from them and its
owner is not opened by tapping an island.

Commands are reached only inside the Nexus session, between hubs that
negotiated the launcher bundle: a commands-first card enters command focus,
and a fresh Enter runs the focused command immediately, in quick mode when
the retained policy allows it and confirmed mode otherwise (see "Launcher bundle v1"). Actions
stay one-shot commands: no text entry, scrolling, plugin layout, or fourth
action. Anything more involved is a page or a surface. BACK is never claimed or
forwarded by an activity, and activity windows never take focus.

Glasses hubs before 1.7.0 let the primary activity claim keys on the idle layer
only (no active surface, visible notice, visible launcher, or camera overlay):
with no actions, center tap opened the owner through `/system/plugin/open`; with
actions, forward/backward selected one and center tap emitted `/activity/action`.
The phone keeps that route valid for them.

### Lifecycle, reconnect, and errors

Activities have no TTL or keep-alive requirement. An activity ends when its
owner ends it, the owner disconnects, it is replaced, or its optional maximum
duration expires. The phone hub owns canonical state and is the single place
that emits `/activity/closed`.

On a glasses capability re-announce, the phone first sends a fresh,
hub-generated clear-all sentinel on `/activity/end` for wire ID
`@nexus-hub:activity`, before resending canonical activities:

```json
{
  "surfaceId": "@nexus-hub:activity",
  "localSurfaceId": "activity",
  "ownerPluginId": "@nexus-hub",
  "seq": 104
}
```

The owner starts with `@`, which is outside the plugin-id grammar, so a plugin
end cannot collide with the empty-slot assertion. The glasses clears all
rendered activities and advances the sequence floor before accepting the
resends. Each resend carries the remaining `maxDurationMs`, not the original
duration; a sub-minute remainder uses the start contract's 60-second wire floor
while the phone retains and enforces the exact original deadline. This prevents
a ghost activity from surviving a phone-hub restart.

Activity errors mirror pins and notices:

- `INVALID_ACTIVITY` — shape, ID, cap, type, or resulting-state validation
  failed.
- `ACTIVITY_RATE_LIMITED` — more than four accepted updates per second for the
  plugin.
- `CAPABILITY_NOT_AVAILABLE` — activity v1 was not announced or the glasses
  cannot accept the activity.
- `ACTIVITY_DISABLED` — launcher bundle: the user turned this plugin's activity
  off on the phone; the start is refused and its current entry ends.

### Interactive activities (launcher bundle)

Between hubs that negotiated the launcher bundle (see "Launcher bundle v1"),
an activity is also a collection entry with an optional destination and inline
commands. Every field below is optional; a phone strips all of them before
forwarding to glasses without the bundle, and the SDK drops them itself when
the bundle is not negotiated.

```json
{
  "surfaceId": "media:activity", "ownerPluginId": "media", "seq": 77,
  "kind": "activity", "glyph": "music", "primary": "Teardrop (M…",
  "headline": "Teardrop (Mad Professor remix)",
  "secondary": "Massive Attack",
  "actions": [
    {"id": "prev", "glyph": "previous", "label": "Previous", "typed": {"type": "media.previous"}},
    {"id": "play", "glyph": "play", "label": "Play", "typed": {"type": "media.play"}, "hubQuick": true},
    {"id": "next", "glyph": "next", "label": "Next", "typed": {"type": "media.next"}}
  ],
  "destination": {"pageId": "media:now", "params": {"session": "spotify"}},
  "activation": "commands",
  "defaultActionId": "play",
  "persistence": "ongoing",
  "state": "live", "userPinned": false, "knownAtWallMs": 1760100000000
}
```

Plugin fields, with patch semantics on `/activity/update` like the rest:

- `destination` — `{pageId, params?}`: one of the owner's own provider pages
  (`<ownerPluginId>:<suffix>`, never `nexus:`), with `params` a JSON object of at
  most 2,048 bytes under the page nesting and number rules. The phone checks the
  owner on start and update; the glasses check it again.
- `activation` — `destination` or `commands`. When absent: a destination makes
  the card open it; else any action makes the first tap enter command focus;
  else the card opens the hub's summary `nexus:activity:<owner>`. An explicit
  mode without its prerequisite is `INVALID_ACTIVITY`.
- `defaultActionId` — names one of the actions; the command focused first.
  Default: the first action.
- `persistence` — `session` (default) or `ongoing`. `ongoing` declares a
  standing entry the user enabled in the plugin ("Keep in activities").
- `headline` — at most 40 characters, none of them a control character: the
  longer form of `primary`, such as a whole track title, for the surfaces with
  room for it. The glasses draw it instead of `primary` on the launcher card and
  in every form of the island, and a headline still wider than its line scrolls
  there in place. `primary` stays required, keeps its 12 characters, and is what
  glasses without the bundle draw. A headline is presentation only: it does not
  tighten the action-id rule below.
- `wholeSecondary` — at most 120 characters, none of them a control character:
  `secondary` uncut, such as a whole destination or street name. The lines that
  scroll a text wider than their room draw it instead of `secondary`: the
  launcher card, the folded island, and the guidance island's street.
  `wholeDetail` — up to two entries of at most 120 characters: `detail` uncut,
  drawn instead of it where a line scrolls, such as the panel's next
  instruction. Both are presentation only, like `headline`, and glasses without
  the bundle draw `secondary` and `detail`. An update that sets `secondary` or
  `detail` without its whole form clears that whole form, so a line never
  scrolls a text its bounded form no longer says.
- per action, `typed` — only `media.previous`, `media.play`, `media.pause` or
  `media.next`. Any other value, known or not, is `INVALID_ACTIVITY`.
- Once any of these fields (or a typed action) is used, every action id must be
  a page-style id (printable ASCII without spaces, at most 128) and ids must be
  unique. Payloads without them keep the permissive v1 rules. A receiver checks
  these rules on the content an update produces, not only on the update.

Hub stamps, phone to glasses only: the phone deletes any plugin-supplied copy
and writes its own, like `ownerPluginId` and `seq`. `state` is `live` or
`offline`; `userPinned` is the user's pin on the phone; `knownAtWallMs` is the
wall-clock time the content was last confirmed live; per action, `hubQuick:
true` marks a quick-eligible type whose family the user approved for this
owner. Glasses read stamps only from the phone; a stamp on a type that can never
be quick does not stand.

**Collection.** Two ambient corners (`MAX_AMBIENT_ACTIVITIES`) and a logical
collection of up to eight entries (`MAX_COLLECTION_ACTIVITIES`), one per owner.
The effective capacity is 8 with the bundle and 2 without. The phone is
authoritative: on a capacity drop (the glasses re-announce without the bundle)
it trims to two deterministically and sends `closed(replaced)` to evicted live
owners before resending. When a new owner starts at capacity, the first match
is evicted: offline entries (oldest `knownAtWallMs`), then unpinned live
non-primary entries (least recently updated), then the unpinned primary, then
pinned entries (least recently updated); evicted live owners get
`closed(replaced)`. Only the primary plus one other get corner islands, and an
offline entry never does. The glasses order the collection: user-pinned first,
then live before offline, then primary, then the latest significant moment
(update or new session start),
then the earliest start, then owner id. The root promotes at most two entries,
frozen per session; the Activities page lists them all.

**Offline snapshots.** When an owner's last registration leaves (not a revoke,
disable or uninstall), an entry with `persistence: ongoing` or `userPinned`
becomes `state: offline`: its content and destination stay, its actions are
dropped, it gets a new `seq` so every older revision is stale, and it has no
island. The phone keeps at most eight such snapshots in its own store and
restores them as offline after a hub restart while the grant is still approved
with `surfaces`. An offline destination still opens (the page broker's cold
bind revalidates grant and registration); its commands are inert. Only a fresh
`/activity/start` from a new approved registration revives it, with a new
`seq`; no service is held alive to keep an entry. An owner `end`, the user
disabling or unpinning a non-ongoing offline entry, revoke, plugin disable,
uninstall and a signer or id change remove it promptly, persisted snapshot
included. Other entries end on disconnect as in v1.

**User preferences.** Per plugin grant key, the phone stores `enabled`
(default true) and `pinned` (default false), separate from grants and live
state and purged with the grant. With `enabled` false the phone refuses that
owner's starts with `ACTIVITY_DISABLED` and ends its entry; `pinned` is stamped
as `userPinned`. Editing them never goes through the grant teardown; a change
resends the affected entry.

**Commands.** With the bundle, the glasses send the command shape on
`/activity/action`:

```json
{"activityId": "media:activity", "id": "play", "invocationId": "c-41-1", "seq": 77, "mode": "quick"}
```

`invocationId` is fresh and a page-style id; `seq` is the revision the wearer
saw; `mode` is `confirmed` or `quick`. Invocation and request ids are opaque and
must remain fresh across glasses process or runner restarts: the phone and
providers can still remember earlier ids. A runtime namespace preserves replay
protection without reusing a restarted session counter.
The phone requires all three and checks:
owner live with a single registration, entry live (not offline), `seq` equal to
its canonical `seq`, action still declared, `quick` only for a quick-eligible
type whose family the owner's policy approves now, at most one pending command
per owner, and an eight-second deadline. It then delivers
`{activityId, id, invocationId, seq, typed?}` to the owner, with `typed` taken
from its own canonical copy, never from the glasses. Old glasses keep sending,
and getting delivered, the v1 `{activityId, id}`.

The phone holds the provider while a command is pending, independently of its
page, skill and immersion sessions, and releases the hold on result, deadline,
failed delivery or cancellation. A refused keep-alive bind does not suppress
delivery to a live registration. Losing that connection cancels its pending
command; activity loss is determined by the registration lifecycle. Android
wake and foreground-service policy is described in `docs/PLUGIN_SDK.md`; it
adds no wire fields, grants or deadlines.

The owner answers on `/activity/result`:

```json
{"surfaceId": "activity", "activityId": "media:activity", "invocationId": "c-41-1", "status": "done", "message": "Playing"}
```

`status` is `done`, `rejected` or `stale`; `message` is at most 64 characters.
The phone stamps the owner, forwards the result to the glasses that hold the
pending invocation, and drops a late or unknown result. A command without a
result by its deadline is shown unconfirmed and is never resent; nothing is
replayed after a reconnect.

**Route geometry and heading.** `/activity/geometry` carries
`{surfaceId: "activity", revision, geometry}` with the "Route geometry" schema
of "Launcher bundle v1". Latest wins by `revision`. It is data plane only: the
phone drops it when only CXR control is up and never queues it, and text
guidance never depends on it. It is cleared when the activity ends or goes
offline. `/activity/heading` carries `{surfaceId: "activity", deg, accuracyDeg?,
atWallMs}` with `deg` in `0 <= deg < 360` and `accuracyDeg` in `0..180`; the
phone keeps at most five a second per owner. The glasses smooth the heading and
treat one older than three seconds as absent.

## Session and page protocol v1

Only the `SESSION` launcher backend opens the session described here; the
`LEGACY` backend keeps the Classic launcher and notice behaviour. `SESSION` is
the default when the phone's last capabilities announcement negotiated the
launcher bundle, and `LEGACY` otherwise; an explicit choice (the phone's, then
the glasses' `launcher.backend`, switched with the
`com.anezium.rokidbus.glasses.action.SET_LAUNCHER_BACKEND` broadcast) outranks
the default; see "Launcher backend". Both hubs negotiate the page protocol
separately from the backend, so support can be announced while page UI and page
requests stay unreachable on `LEGACY`.

Version 1 specifies consultation: a root built from live state, four typed hub
templates, authenticated provider routing, and labelled immersion launches. A hub
announces `pageSessionVersion: 1` only once it implements every requirement below
for its side; until both hubs of a pair do, pages stay unreachable. Version 1 by
itself does not cover a foreground resolver, per-app ambient modes, notification
history, late notice replies or a composer, maps, images, or Ink page bodies.
The launcher bundle, negotiated separately (see "Launcher bundle v1"), adds the
collection of interactive activities, typed and quick actions, the
`conversation`, `media` and `route` bodies with the hub composer and route maps,
notification history with exact-thread destinations, and ambient preferences;
everything it adds is described where it changes this protocol, and nothing of
it applies to a pair without it. Activity islands take no input on either
backend.

### Base, session, and anchored frames

The base is the native app or exclusive Nexus immersion underneath. A Nexus
session is a hub-owned excursion over that base, with an anchored root and up to
six frames **including the root** (five pages). Closing the session restores the
still-live base without forwarding BACK or emitting `PLUGIN_CLOSE(switch)`.
Immersions are not stacked in v1. Opening a consultation page never calls
`/launcher/open`, `/surface/show`, or `/ink/show`.

The root has at most six stops, in this order: the head activity, a second
activity, the current notification preview, `Activities · n` when more than two
activities are live, `Notifications · n`, Applications. Optional stops are
omitted when absent. The head activity is the shipped primary activity at the
moment the session opens. Root order, stop membership and card sizes are frozen
from the accepted triple tap until the session closes, except that a withdrawn
notification preview is removed; surviving selection follows its identity and a
replacement target requires a fresh contact. Values inside a card may update
in place. Newly started activities wait for the next session. An activity
that ends stays in place as Ended and inert until the session closes; STEP moves
past it normally and SELECT on it does nothing. Arriving notices update the
existing preview and counter without moving selection or inserting a stop. The
root builder accepts any number of activities. Without the launcher bundle the
capacity stays two. With it, the collection holds up to eight and the root order
is: up to two activity cards (user-pinned first, see "Interactive activities"),
then one notification stop, then `Activities · n` when the collection holds
more than the promoted cards, then `Notifications · n`, then Applications, still
at most six stops and frozen per session.

With the launcher bundle a destination-first card opens its destination page
directly, with its params: no detail page, no `onNexusOpen`/`onNexusClose`, no
change underneath. A commands-first card's first tap enters command focus on
`defaultActionId` and never executes. In focus, STEP moves along the plugin
commands and then hub-owned navigation slots. A card with a destination has
`Open page`; typed media labels it `Open player` and omits the redundant `Open app`
slot. Other launchable owners retain `Open app` when available in Applications;
a pages-only owner (`LAUNCHABLE=false`, bundle v7) never has one.
The selected live commands-first card previews the strip without a selected
control. A fresh SELECT in command focus runs the focused one immediately,
in quick or confirmed mode; BACK leaves focus first. An offline entry still opens its
destination, its commands are inert, and Open app stays available. `Open app`
launches directly on a fresh tap, and a destination page opened
from an activity ends with a hub row `Open app` for a launchable owner.

Media page controls are part of the player, not a separate Back destination:
one BACK pops that media frame even with a transport button focused. It returns
to its containing Nexus menu. Card command focus, confirmation panels, composer
capture and full-map commands retain their existing Back behavior.

`Notifications · n` counts the readable notices the hub retains in memory, which
is at most one: the current notice, or the last one after it was dismissed or
expired. It is not a history and survives no restart. Its page is a local
document of that notice's source, time and content, with the shipped redaction
and hidden-preview policy applied; it carries no armed answer, dismissal or
reply. A Relay notice page offers a navigation row to Relay's own thread list;
without the launcher bundle there is no authenticated thread reference in the
notice wire, so the hub never guesses an exact thread from sender or text.

With the launcher bundle the glasses keep a notification history instead: in
memory, never persisted, newest first, at most 30 entries and a 24-hour display
age (a display bound, not a reply lease). An entry holds its owner, its
`eventKey` and `destination` when the notice carried them, the conversation
flag, its label, the text as shown on the band (the owner's redaction and the
wearer's hide choices preserved), its arrival time, and a local state `new`,
`seen`, `handed_off` or `withdrawn`. A withdraw marks matching entries
withdrawn and removes their promoted launcher preview, including beneath an open
page. History entries remain consultable in Notifications. A surviving root
selection keeps its identity; replacing a withdrawn selected preview requires a
fresh contact after the new target is drawn. A purge removes the owner's entries, then refreshes every root
already open or beneath a page from the remaining history: a stop that still
references the purged owner after that refresh becomes an inert `Notification
removed` placeholder in the same slot, while a generic preview may instead
follow a surviving entry of another owner; a link loss keeps entries but leaves them read-only
until the phone is back. The root's notification stop is
an aggregate card (`<n> conversations`, opening the owner's main page) when the
newest live conversation entries come from more than one thread of one owner;
else a conversation card for the newest conversation entry, which opens its
exact `destination` directly and keeps its identity under focus while resolving
in place to handed off until withdrawn; else the generic preview of the newest
non-withdrawn entry. A root with only withdrawn entries has no notification
preview. The armed band is unchanged.

Applications lists Nexus plugins and native apps as the shipped launcher catalog
merges them. A plugin that provides pages and is reachable over a negotiated
pair opens its `<pluginId>:main` page. Every other plugin row carries the app's
name alone; selecting it shows a local panel naming the plugin and saying the
app opens over the glasses screen, with Open preselected and Cancel, and only SELECT on
Open launches the immersion. BACK cancels; a late surface of a cancelled launch
is closed unseen. Native apps and the hub camera launch locally and close the
session on success. A page failure never turns into a launch. Entering
Applications from the root freezes its entries and their order: refreshes and
More pages keep that order, labels and availability follow the catalog by entry
key, a removed entry stays in place as an inert row, an entry added since waits
for the next entry, and a launch still checks the catalog as it is when it runs.

### Gate and gesture ownership

Triple tap opens a visible Opening… gate for 800 ms. All touchpad classifications
and ring gestures are absorbed during the gate, including classifications that
arrive later for contacts begun inside it. Input ownership stays with the captured
gesture through repeats and UP; it is never retargeted to a dying layer. The
host identifies the source first, passes reserved hardware keys, applies the gate,
recognises GLOBAL from validated touchpad contacts, then dispatches to the session.
The ring is an optional accelerator and has no GLOBAL gesture.

| Context | Tap / SELECT | Swipe / STEP | BACK | Triple tap / GLOBAL |
|---|---|---|---|---|
| Native app or Nexus immersion, session closed | underneath | underneath | underneath | opens root |
| Native home with a primary activity island, session closed | underneath | underneath | underneath | opens root, island selected |
| Notice that claims input today, within its window | existing preselected answer policy | existing action/page policy | dismiss band | not recognised: double tap to dismiss first, then triple tap; dismissed notice is an unarmed root preview |
| Unarmed notice or expired window | underneath | underneath | underneath | opens root; notice remains consultable |
| Opening gate | absorbed | absorbed | absorbed | absorbed |
| Session root | open selected page | bounded selection, no wrap | close and restore base | stay at root |
| Page | activate row or open next frame; from read text, reach its rows | row selection, or a page of read text | from the rows of read text, return to the text; otherwise pop one frame | return to same root |
| Activity command focus (launcher bundle) | run the focused command, fresh contact only | next command, then Open app | leave focus | return to same root |
| Composer capture (launcher bundle) | finish to a draft, nothing sent | consumed | cancel, previous draft kept | not recognised: finish or cancel first |
| Focused editable field in an immersion | field | field | field | disabled, preserving Bluetooth keyboard protection |

An armed notice is an opaque host-supplied fact: the detector does not recognise
triple tap while any visible notice can claim input, and the reducer also refuses
it. The first contacts would otherwise spend the notice answer before recognition.
The shipped notice dispatcher keeps all its claims: interactive/action notices
claim confirm, multi-action or paged notices claim directions, BACK dismisses a
visible band, backdrop notices claim otherwise unhandled classifications, camera
suppresses notice input, and editable fields reclaim confirm/directions. A notice
arriving inside a session only updates snapshots and counters; its deadline
continues, and hidden answers/dismissals cannot fire. Outside a session, notice,
Classic launcher, surface/editor, then native pass-through keep their ownership
order. Long press and two-finger gestures belong to firmware. The HUD is 480×640
portrait at 240 dpi with green monochrome additive optics.

### Paths, provider identity, and payloads

The six page paths carry JSON objects. The whole `/page` root is reserved: a
plugin may send only `/page/response` and `/page/result`, and only about work
the hub recorded for it; it can declare no `/page` receive prefix, and the four
hub-to-provider paths are delivered to their one owner, never fanned out.

| Path | Direction | Fields |
|---|---|---|
| `/page/request` | hub → provider | `requestId`, `sessionGeneration`, `frameIndex`, `pageId`, optional `params` object, `reason`: `open`, `refresh`, or `retry` |
| `/page/response` | provider → hub | `requestId`, `sessionGeneration`, `frameIndex`, `pageId`, then a page or `error` |
| `/page/action` | hub → provider | `invocationId`, `sessionGeneration`, `frameIndex`, `pageId`, `revision` seen by the wearer, `actionId`; launcher bundle: optional `mode` (`confirmed`, `quick` or `compose`, absent = `confirmed`), `text` (compose only), and the phone's copy of the action's `typed` |
| `/page/result` | provider → hub | `invocationId`, `status`: `done`, `rejected`, or `stale`, optional `message` (64 characters), optional `replacement` containing a full page response; launcher bundle: optional `code` (printable ASCII, at most 32) |
| `/page/visibility` | hub → provider | `pageId`, `visible` boolean; `leaseUntilMs` required when visible and absent when covered |
| `/page/closed` | hub → provider | `pageId`, `reason`: `back`, `session_closed`, `timeout`, `link_lost`, `replaced`, or `frame_limit` |

`sessionGeneration` and `revision` are nonnegative JSON integers representable as
signed 64-bit values. `frameIndex` is an integer from 0 through 5; 0 names the
root, and the first page frame is 1. Every id is a nonempty string of printable
ASCII without whitespace, at most 128 characters. These page identities have a
broader grammar than descriptor plugin ids and confer no provider authority.

A provider's pages live in its own namespace, `<pluginId>:<suffix>`, and its
conventional entry page is `<pluginId>:main`; the complete id still obeys the
id rules above. Pages the glasses hub draws itself use `nexus:` and are answered
in-process by the glasses hub: they never travel on the bus and stay readable
without a phone. No plugin may provide or author a `nexus:` page.

Additive transport metadata rides on the existing paths; old fields keep their
meaning and unknown fields stay ignorable:

| Field | On | Meaning |
|---|---|---|
| `pluginId` | every page path | The authenticated owner. The phone hub stamps it from the verified sender on responses and results, overwriting anything supplied, and uses it to route the four hub paths to their owner. |
| `providerRegistrationId` | the four hub paths | Opaque registration epoch the phone hub generates. The phone records work against the exact registration, binder and grant that received it, and stamps the sender's current epoch on answers; an echoed epoch is never trusted, and replacing a registration cancels its work even for the same app. |
| `sessionGeneration`, `frameIndex` | visibility, closed | The frame the call concerns. A page id alone cannot tell two frames apart; refresh keeps the frame identity while the request id changes. |
| `remainingTimeoutMs` | request | What is left of the glasses' absolute eight-second budget when sent, never above 8,000. The glasses' own deadline stays authoritative on arrival. |
| `minimumRevision` | request | The revision floor the frame retains, when it retains one, so a cold provider can answer without rolling back. |
| `leaseDurationMs` | visible visibility | What is left of the lease on the glasses when sent, 1 to 120,000. `leaseUntilMs` stays a glasses-clock deadline the phone and provider treat as opaque; a provider times its lease with this duration on its own clock. Covered visibility has neither. |

A successful `/page/response` additionally requires `revision`, `template`,
`title` (at most 48 characters), `body` (an object), `actions` (an array), and
`live` (a boolean). Each action is `{id, label, kind, confirm}`: label is at most
24 characters, kind is `hub`, `plugin`, or `immersion`, and confirm is a strict
boolean. Action ids must be unique within a page. With the launcher bundle a
`plugin` action may add `typed` (see "Typed actions"; an unknown type leaves an
ordinary action, a malformed known one is `INVALID_PAGE`, and on other kinds it
is ignored), and the phone stamps `hubQuick: true` on approved quick actions
after deleting any a provider supplied. Action targets still carry no params. An optional `data` object
inside `body` is the template dataset; if an additive top-level `data` object is
supplied, the same dataset cap applies there. An error response carries the four
correlation fields and `error` instead of any successful-page fields. A
replacement in a result is a successful response for the same session, frame,
and page, with a higher revision.

```json
{
  "requestId": "s1-r1", "sessionGeneration": 1, "frameIndex": 1,
  "pageId": "nav:main", "reason": "open", "remainingTimeoutMs": 7940
}
```

```json
{
  "requestId": "s1-r1", "sessionGeneration": 1, "frameIndex": 1,
  "pageId": "nav:main", "revision": 4, "template": "summary",
  "title": "Navigation",
  "body": {"primary": "Turn right", "secondary": "Rue de Rivoli",
           "facts": [{"id": "distance", "label": "Distance", "value": "300 m"}],
           "items": [{"id": "commands", "label": "Commands",
                      "target": {"pageId": "nav:commands"}}]},
  "actions": [], "live": true
}
```

### Typed template bodies

The envelope is validated first, for size and correlation, with the body kept
opaque. The body is then decoded by the one shared typed codec before anything
is drawn or acted on. Every page-capable pair draws four templates. A pair that
negotiated the launcher bundle also draws `conversation`, `media` and `route`;
without it they remain valid envelope names that are unavailable: such a page is
shown as needing a newer Nexus and never opens an immersion instead. Each
template has its own decoder: an unknown or unavailable template is never read
as another one. `ink` stays reserved, and no Ink page profile is announced.

| Template | Body |
|---|---|
| `summary` | optional `primary`, `secondary`, `text` strings; optional `facts` array of `{id, label, value}`; optional `items` |
| `selectableList` | required `items` array; optional `emptyText` |
| `document` | required `segments` array of `{id, kind, text}`, kind `header`, `prose` or `aside`; optional `items`, `footer` |
| `commands` | required `items` array; optional `text` |
| `conversation` (bundle) | required `threadKey` (page-style id); optional `caption` (64); required `messages` (at most 64, oldest first) of `{id, role, sender?, text, status?, image?}`; optional `composer` `{recipient, sendActionId, maxChars, replyable, unavailableText?, unavailableSub?, tools?, layout?, dictateLabel?, typeLabel?, sendLabel?}` (`image` and the five composer fields from bundle v5) |
| `media` (bundle) | required `title` (120, nonblank) and `state`; optional `artist`, `album` (120), `source` (48), `status` (120); `controls` (at most 3 action ids, swipe order); optional `defaultControl` |
| `route` (bundle) | required `position` (`live`, `stale` or `none`); optional `maneuver` `{glyph, distance, street?, eta?}`, `facts` (at most 6), `follow` and `overview` geometry, `ribbon`, `fixAgeS` |
| `image` (bundle v6) | required `image` artwork object `{encoding, width, height, data}`; optional `caption` (240). The envelope's title and actions apply; no body rows. See "Image pages (bundle v6)". |

The bundle bodies have rules of their own:

- `conversation`: `role` is `received`, `ours` or `unknown`; sides come from it
  alone and `unknown` gets no side. `sender` is at most 48 characters, `text` at
  most 2,000. `status` is `handed_off` or `unconfirmed`; there are no
  per-message times and no read or delivery marks, and the capture time lives in
  `caption`, one per page. `composer.sendActionId` must name a page action typed
  `compose.send`; `recipient` is at most 48 characters, `maxChars` 1 through
  1,000, and `unavailableText`/`unavailableSub` at most 64. A provider uses the
  same value for `threadKey` and for its notices' `eventKey`. From bundle v5 a
  message may carry an `image` thumbnail and the composer its `tools`,
  `layout` and labels; see "Composer tools and message thumbnails (bundle v5)"
  for their rules. Below v5 those fields are ignored, as any unknown field is.
- `media`: `state` is `playing`, `paused`, `stopped`, `none` or `unavailable`.
  Every control names a page action typed `media.*`, ids are unique, and
  `defaultControl` is one of them. Controls are the hub's command strip, not
  rows.
- `route`: `maneuver.glyph` is at most 32 lowercase letters, digits and hyphens;
  `distance` at most 16 characters, `street` 120, `eta` 32. `follow` and
  `overview` follow the "Route geometry" schema. `ribbon` is `{line?, stops,
  between?, note?}`: `line` at most 16 characters, up to 16 `stops` of `{name
  (32), time? (8), state}` with `state` `passed`, `upcoming` or `alight`,
  `between` `{after, fraction}` with the vehicle `fraction` (0..1) of the way
  from stop `after` to the next, and `note` at most 160 characters. The whole
  page still fits 65,536 bytes.
- No row of any template may target an action typed `compose.send`: a send is
  reached only through the composer.

A row is `{id, label, sub?, enabled?, target?, checked?, icon?}`; `enabled`
defaults to true. With the launcher bundle, the optional boolean `checked` draws
a checkbox mark; it is meant for a row whose target is an action typed
`setChecked`. From bundle v7, `icon` is the row's own `mono1` mark; see "Row
icons and pages-only applications (bundle v7)" for its rules. A
target is exactly one of `{pageId, params?}` or `{actionId}`; a row without one
is readable but inert, and a disabled row can be selected but SELECT does
nothing. Row, fact and segment ids follow the page id rules and are unique within
their array. A provider's navigation targets stay in its own namespace; an
action target names one of the envelope's `actions` and confers no authority of
its own. Unknown fields are ignored; wrong types, duplicate ids, missing or
undeclared targets make the page `INVALID_PAGE`. Bodies carry bounded typed
content: no markup, no URL is fetched, nothing is executed.

| Body limit | Value |
|---|---:|
| Rows / facts / document segments | 64 / 16 / 240 |
| Row and fact label, summary `primary` | 120 characters |
| `sub`, `secondary`, `footer`, `emptyText`, fact `value` | 240 characters |
| Summary and commands `text`, each segment | 4,096 characters |
| Serialized row target `params` | 2,048 bytes |

Characters count UTF-16 code units, as the title and action label limits do.
These limits add to the envelope's; the whole response still fits 65,536 bytes,
and a document provider sizes its page to that whole budget. A provider may
shorten its own text before sending; the hub never truncates a received page.

A document is read page by page through its text measured at the HUD, inside
the chrome and the current top inset, before its rows. Summary and commands
text is drawn as is when it fits the viewport together with the page's first
row and each fact is whole in its capped lines; when it does not, the glasses
read it the same way as a document, each fact as one `label · value` line.
Text found too long opens in reading, whenever it is found: on opening, on a
Retry, or later by a live revision, a refresh or a larger inset. When the
wearer then holds a row past the first, or a row a newer revision removed, the
rows and that selection stay instead, and BACK reaches the text. Once found
too long, the text stays read that way until the frame is opened or retried
again, even if a later revision or a smaller inset would let it fit. STEP
pages the measured text, SELECT reaches the rows and never acts on the text,
and BACK from the rows returns to the text before it pops the frame. The
reading position names text, not a screen, so it survives relayout, live
revisions, cover and uncover.

### Limits, correlation, and errors

| Limit | Value |
|---|---:|
| Version | 1 |
| Opening gate | 800 ms |
| Still-loading hint | 2,000 ms |
| Absolute page/action deadline | 8,000 ms from initiating selection |
| Cold provider registration within that deadline | at most 5,000 ms |
| Visible lease | 120,000 ms |
| Lease renewal window before expiry | 30,000 ms |
| Frames including root / root stops | 6 / 6 |
| Id / title / action label / result message | 128 / 48 / 24 / 64 characters |
| Actions per page | 64 |
| Serialized `params` / dataset `data` object | 2,048 bytes each |
| Entire serialized page response, or result with its replacement | 65,536 bytes |
| Sum of retained frame snapshots | 524,288 bytes |
| JSON nesting depth, payload object counted as level 1 | 8 levels |
| Text form of any JSON number | 32 characters |

Byte limits use `toString().toByteArray(Charsets.UTF_8).size`, including object
syntax, correlation fields and transport metadata, not character counts or
transport compression; the phone hub rechecks a response after stamping it.
Pages above the small CXR control-plane limit need SPP. Oversize values are
rejected rather than truncated. Validation walks a payload iteratively before
serializing it: deeper nesting, any string longer than 65,536 characters, any
number whose text exceeds 32 characters, any value that is not a JSON object,
array, string, number, boolean, or null, or a value whose minimum serialized
size already exceeds its cap is rejected first, and a value that cannot be
serialized is invalid. Where raw ingress bytes are available they are bounded
before parsing. Before accepting a snapshot that would exceed the cumulative
bound, the hub evicts the oldest covered snapshots while retaining their page
ids for a later refresh.

- `INVALID_PAGE_REQUEST`: request, action, result, visibility, or closed shape,
  enum, id, or parameter validation failed.
- `INVALID_PAGE`: invalid response shape, template, body, target, action, label,
  dataset, nesting, or serialization.
- `PAGE_TOO_LARGE`: the whole response, or result, exceeds 65,536 UTF-8 bytes.
- `PAGE_TIMEOUT`: no usable page arrived by the absolute eight-second deadline.
- `PAGE_UNAVAILABLE`: the provider cannot supply the page, or the phone hub
  invalidated the provider's work.
- `FRAME_LIMIT`: opening another frame would exceed the six-frame stack.
- `STALE_GENERATION`: request/session/frame/page correlation no longer matches.
- `UNCONFIRMED_ACTION`: an invocation has no result by its eight-second deadline.

Only the visible top frame may have a pending request. Another SELECT while
loading is ignored. Responses to a cancelled, popped, timed-out, superseded, or
closed request are dropped and never reopen a session. Retry always creates a
fresh request id. Refresh preserves the previous snapshot, readable but inert,
while validating it; at two seconds a still-loading hint appears, and at eight
seconds the frame becomes unavailable with the dated last snapshot, Retry, and
Back. An unavailable frame draws the failure, dated, over its retained content,
dimmed and inert: summary text and facts, list rows, or a document, never its
actions. Content too tall for that space is read page by page from the reading
position the wearer had reached; SELECT then reaches only Retry and Back, and
BACK from them returns to the content before it pops the frame. It never falls
back to immersion automatically. Deadlines are judged on
each reply's arrival time, not on the next timer tick: a response to a pending
request arriving at or after that request's deadline times the frame out, and a
result arriving at or after its invocation deadline leaves the action
unconfirmed. The phone hub never hands an action to its provider at or after
that deadline, even when its delivery waited and no timer ran. Live revisions answer no pending request, so no request deadline
applies to them; they follow the lease alone and are accepted strictly before
`leaseUntilMs`, dropped at or after it. They also require the visible frame, its
current session/request identity, `live: true`, and a strictly higher revision;
covered, stale, or duplicate revisions are dropped. Revisions stay monotonic per
frame across refresh and retry: a correlated response below the highest
revision already shown is dropped as stale, and an equal revision keeps the
displayed content. An equal revision is therefore only for content the provider
knows to be identical: a provider that rebuilds a page without knowing that, as
after its service was destroyed and bound cold again, answers strictly above
`minimumRevision`. When a refresh or a Retry is answered with the very snapshot
the frame retained, a document keeps the pages already measured for it, so
reading goes on paging from there. A refusal to open a seventh frame allocates nothing: the hub
shows a local status and sends no close for any frame.

### Visibility, actions, link loss, and negotiation

Covering a frame sends `visible: false`, drops its lease, and invalidates pending
work, including an action already queued for its provider. Uncovering sends `visible: true` with a fresh lease and requests
`reason: refresh`, keeping the snapshot displayed. A page displayed on a frame
that holds no lease (its first display, or after Retry) also sends `visible: true`
with a fresh lease; a refreshed, uncovered frame keeps the lease sent on uncover.
A visible frame renews its lease within 30 seconds of expiry. A lease that
expires without renewal voids that frame's live context on the phone.

The glasses hub invokes a plugin row immediately on a tap, whatever its
`confirm` flag says. With or without the launcher bundle, the tap must keep the
fresh-contact rule (see "Launcher bundle v1"): only a press begun after the
current target was drawn acts. The invocation stays bound to the provider
registration, page, action and shown revision; loading, unavailable and
invalidated frames cannot act, and a frame with an invocation pending sends no
second one. Each tap creates one invocation with a fresh id and the shown
revision. Its mode is `quick` only for a quick-eligible type stamped `hubQuick`
whose family the latest `/core/policy/quick-actions` approves for that owner;
otherwise it is `confirmed`. Without the bundle, the tap invokes in `confirmed`
mode with the existing v1 guards and the draw acknowledgement binding it to the
shown revision. `confirmed` names the wire mode, not a dialog.
The composer's own Send remains separate and sends `mode: compose` with its text.

With the bundle the phone keeps each frame's full action map, not ids only, and
checks the mode: `quick` only for a quick-eligible typed action whose family
the owner's policy approves at that moment; `compose` only for an action typed
`compose.send` on a `conversation` page whose composer names it, with non-blank
text of at most the composer's `maxChars` (and never above 1,000); `confirmed`
never for `compose.send`. It delivers `mode`, `text` and its own copy of
`typed` to the provider, and the SDK checks the mode against its own sent page
once more. A result `code` refines the outcome; the hub acts on two:
`authority_lost` keeps the text and stops offering Send for it; `not_sent` on
a `rejected` send says nothing left the phone, so the draft stays sendable
instead of being shown unconfirmed. The phone hub forwards, and the SDK dispatches, an
action only for a frame whose current request was answered with a valid page
that was sent on, at its shown revision and naming an action that page
advertised, while the frame is visible under an unexpired lease; the phone hub
checks this again when the queued delivery runs, and the SDK against its own
lease. A refresh suspends that right until its own answer is sent, and a
refused, invalid or below-floor answer, or a failed send, clears it. A pending invocation
blocks another SELECT. `done`, `stale`, and `rejected` clear it; rejection keeps
the page. A lost acknowledgement becomes Unconfirmed and is never resent. A
provider's `kind: hub` action gives it no hub control and is rejected; only
hub-authored local navigation is handled. `kind: immersion` can only open that
provider's own immersion, directly on a fresh tap. Notice answers keep
their existing reply-token validation and are not offered from pages yet.

On total link loss all provider frames become inert unavailable, keep bounded
snapshots, and lose leases, pending requests, and invocations; local `nexus:`
frames stay readable. Local BACK still pops frames without sending anything to
the disconnected provider. The session stays open. Restoration replays nothing;
an explicit Retry with fresh authorization is required. Losing only SPP while
CXR stays up ends just the frames whose last page sent to the glasses needed the
data plane, that is whose envelope exceeds the 3 KiB CXR message: the phone hub
drops them and tells their provider `link_lost`, the glasses hub keeps their
snapshots inert by the same rule, and smaller pages go on over CXR. A page that
needs SPP and whose send had started when SPP went, before the phone hub
recorded it as sent, counts as lost too, never as shown; one still waiting to be
sent when SPP dropped and came back is sent over the new session and counts.
Nothing replays when SPP returns. Base
restoration only promises a still-live base; an Ink immersion closes on link
loss under its existing contract.

Grant revocation, package removal, provider death and replacement of the
provider's registration are cancellation boundaries too. The phone hub cancels
that provider's pending requests, invocations and leases, sends a hub-stamped,
correlated `PAGE_UNAVAILABLE` on `/page/response` for each affected retained
frame, rejects any later reply tied to the earlier registration even when its
ids still match, and sends nothing more to it. The glasses hub treats that
trusted invalidation as owner-scoped: it cancels that owner's work and keeps its
snapshots inert in every affected frame, even with no request pending and under
a pending immersion launch.

Provider binding is separate from immersion. To answer a request the phone hub
must use the provider's live registration, or bind its plugin service cold
through its own connection, within at most five seconds of the eight-second
budget; a cold failure is a correlated error, never a launch or a rebind loop. It
must never open the plugin, adopt a surface, acknowledge an open, or close, hide,
unbinds, mutes or refocuses a live base immersion, even one of the same plugin.
It keeps a page-only `BIND_AUTO_CREATE | BIND_IMPORTANT` binding while that plugin
has a visible leased page, a pending request or an action awaiting its result or
existing deadline. Expiry of the visible lease alone does not release an action
already delivered; covering or closing still cancels it. The hub tells the owner
about a close before unbinding, and releases
the binding when no demand remains. Page traffic is never queued while a link is
down, between the hubs or between a provider and the phone hub: the SDK sends a
page answer, revision or result over the live Binder or drops it, and a send
that failed grants no publishing or action right. The phone hub applies a
page's revision, actions and transport needs to its frame only once that page
was sent to the glasses; a page it could not send, an answer, a live revision or
a result's replacement, or one needing SPP when SPP was lost between the start
of its send and its recording, ends the frame on both sides, with a small
correlated
`PAGE_UNAVAILABLE` to the glasses and `link_lost` to the provider. Logs carry
ids, sizes and error codes, never page text.

Pages need **both** hub announcements on `/system/hub/capabilities` to carry
`pageSessionVersion: 1` over the current link; an absent, malformed, negative or
newer value means unsupported, and support resets on disconnect, hub restart and
a replacement connection. When the negotiated version changes while the link
stays up, the glasses hub tells the session and its launcher catalog: without
support every provider frame turns inert and Applications offers the immersions,
and support coming back replays nothing. The phone hub then tells each opted-in provider its
effective version with an owner-scoped `/system/hub/capabilities` message
carrying `pluginId`, `pageSessionVersion` (1 or 0) and, from a phone that
implements the launcher bundle, `launcherInteractiveVersion` (the negotiated
bundle version, 0 without it), at registration and on every change; plugins
without the metadata receive nothing new, and a missing update means
unsupported. Provider opt-in is additive descriptor metadata
`rokidbus.plugin.pages` with string value `"1"`; any other value means no pages
and never invalidates the plugin or its grant. It is never a new
`PluginCapability` value. Template pages need the `surfaces` grant. A mixed or
old pair keeps today's launcher, activities and immersions, and API v3 and the
old-plugin immersion entry points remain intact. No `/core/*` route becomes a
plugin power.

## Launcher bundle v1

The launcher bundle completes the Nexus launcher: interactive activities
("Interactive activities"), typed and quick actions, the `conversation`,
`media` and `route` page bodies, notice destinations and withdrawal, route
geometry, the hub composer, ambient preferences and the launcher backend
choice. It is one additive negotiation beside every existing tier; no existing
version is raised. HUD copy is English, like the rest of the session chrome.

### Negotiation and old peers

- The glasses announce feature bit `65536` (`LAUNCHER_INTERACTIVE`, `1 shl 16`)
  and `launcherInteractiveVersion: 1`. Bits 13–15 belong to the released
  `/core/files` explorer and its lanes.
- The phone announces `launcherInteractiveVersion: 1` in its own capabilities.
- The pair runs `min(local, remote)` when both are at least 1, else 0. Unlike
  the exact-match tier versions, every later bundle version must be a superset
  of the one before, so a newer peer runs the older bundle with an older one.
  `pageSessionVersion`, `activitySurfaceVersion`, `activityExtrasVersion` and
  `noticeSurfaceVersion` keep their exact-match rules unchanged.
- Nothing in the bundle is active unless the negotiated version is at least 1.
- Plugins learn it from the plugin-visible bit `65536`, exposed only while both
  hubs negotiated the bundle (like `ACTIVITY_EXTRAS`), and page providers also
  from `launcherInteractiveVersion` on their owner-scoped
  `/system/hub/capabilities`.
- New fields are optional everywhere. A phone strips every bundle field from
  activities, notices and pages before forwarding to glasses that did not
  negotiate it, and keeps the v1 behaviours there: eviction at two, end on
  disconnect, every page action in confirmed wire mode. Older glasses retain
  their confirmation panels; these glasses invoke on a tap even with an older
  phone. Glasses never act on a bundle field
  unless the phone negotiated the bundle. Old plugins keep working unchanged.

### Cover and player anchors (bundle v2)

Current hubs announce `launcherInteractiveVersion: 6`; v1 above remains the
baseline. Version 2 adds optional `artwork` on an activity and a `media` page body:
`{"encoding":"mono1","width":96,"height":96,"data":"..."}`. Dimensions are
integers from 1 through 128. Standard Base64 `data` is at most 2,732 characters
and decodes to exactly ceil(width * height / 8) bytes, never more than 2,048.
Pixels are row-major, most significant bit first; 1 is phosphor, 0 transparent.
No URI, network request or new capability is involved. Missing activity patch
artwork preserves the old value; explicit null clears it. Malformed previews
invalidate the containing start, update or typed media body.

A `media` body may also carry `positionMs` and `durationMs` (integer milliseconds,
0 through 604800000), `playbackSpeed` (finite number, -16 through 16, default 1)
and `advancing` (boolean; absent follows PLAYING). Position is an anchor at
publication; local drawing advances it while visible. Providers publish real
seek/speed/state changes, not periodic progress ticks. Bundle v1 peers get these
fields stripped from activities, page bodies and result replacement bodies;
their existing typed controls and text remain usable. No exact-match tier
version changes.

### Detailed covers (bundle v3)

Version 3 also accepts `artwork.encoding: "jpeg"` with integer `width` and
`height` from 1 through 256. `data` is standard Base64, at most 43,692 characters
decoding to at most 32,768 bytes. The JPEG header's dimensions must match; the
renderer also checks decoded bounds before allocating its bitmap. The compressed
cap leaves room for Base64 and Media Deck's metadata inside the 65,536-byte page
limit; the full envelope remains subject to that limit. JPEG preserves continuous
tones and uses filtered scaling in the player, card and compact pin. This reuses
the media image encoder, with a tighter compressed cap for inline page transport.
If an activity image cannot fit the available CXR-only transport, the phone clears
only the outgoing artwork and delivers the text and controls with the same stamped
identity and sequence. Canonical state retains the JPEG for an SPP reconnect resend.
For a media `/page/response` (initial or live revision) or `/page/result` replacement,
`NO_DATA_PLANE` likewise permits one retry with explicit artwork null, but only
when the complete resulting envelope fits CXR. The phone preserves the page,
revision, action identities and correlation fields and determines transport
requirements from the payload actually sent. If mandatory content still needs
SPP, the page fails closed as before; clearing optional artwork never loosens
an action guard or the page limits.
No URI, network fetch, binary asset reference or additional grant is introduced.

Mono1 remains valid unchanged. With bundle v2, JPEG becomes explicit artwork null
in SDK and phone output, including page-result replacement bodies: older peers
show their glyph fallback and never retain a previous track's cover. Bundle v1
still strips the artwork key completely. `supportsLauncherImageArtwork()` reports
whether the pair negotiated v3; `supportsLauncherArtwork()` still reports v2 or
later.

### Composer tools and message thumbnails (bundle v5)

Version 5 lets a `conversation` page shape the hub composer's bar and put a
thumbnail in a bubble. Nothing here adds a capability, a path a plugin may
send, or a way for a plugin to send text: Send stays the hub's, exactly as in
"Composer capture" below.

The `composer` object gains:

| Field | Rule |
|---|---|
| `tools` | at most 3 of `{id, label, actionId, glyph?}`. `id` is a page-style id, unique among the tools and never `dictate`, `type` or `send`. `label` is nonblank, at most 12 characters. `actionId` names one of the envelope's `actions` of kind `plugin` not typed `compose.send`, or of kind `immersion`; a `hub` action, a send or an unknown id make the page `INVALID_PAGE`. `glyph` is a shared glyph name (lowercase letters, digits, hyphens, at most 32); a hub that does not draw that name shows the label alone. |
| `layout` | the bar left to right: strings `dictate`, `type`, `send` and the tool ids, each at most once, every declared tool present, nothing else. A `dictate` or `type` left out is hidden. `send` is always drawn, first when left out. Without `layout` the bar is `send`, `dictate`, `type`, then the tools in their order. |
| `dictateLabel`, `typeLabel`, `sendLabel` | nonblank, at most 12 characters; the hub's own words otherwise. |

A `replyable` composer must keep `dictate` or `type` in its bar, so a draft
can be made for Send; a composer with `replyable: false` may hide both and
show tools alone, but while it is unavailable the hub draws its own line and no
button at all. Send keeps every existing rule: it exists only for a ready
draft of this exact thread, is focused first then, and sends only on a fresh
tap after the text was drawn. A hidden `type` sends a failed dictation to
`dictate` instead (or to the first tool when neither is shown).

A tool is a composer button like the hub's own: a tap focuses the bar, STEP
walks it in `layout` order, and a fresh tap on a focused tool acts. A `plugin`
tool invokes its action on `/page/action` in `confirmed` mode with the shown
revision, like a plugin row; the phone and the SDK check it as they check any
action. An `immersion` tool opens the provider's own immersion as the launcher
would, and the glasses add to `/launcher/open` a `context`:

```json
{"pluginId": "meta", "context": {"pageId": "meta:thread", "params": {"thread": "t1"},
 "threadKey": "t1", "toolId": "photo", "actionId": "camera"}}
```

`pageId`, `threadKey`, `toolId` and `actionId` follow the page id rules and
`params` the page params bound (2,048 bytes). The phone parses it fail-closed:
a context that is malformed or whose `pageId` is not in the named plugin's own
namespace refuses the open (`BAD_CONTEXT` in the journal) rather than opening
blind. An accepted context reaches the plugin on `/system/plugin/open` as
`type: composer_tool` with the same `context` object; the SDK hands it to
`onOpen(openType, context)` and drops a context for another provider's page. An
older phone ignores `context` and opens the plugin plainly; a receiver that
does not know `composer_tool` opens as `open`.

Each message may carry `image`, the "Detailed covers" artwork object (`mono1`
or `jpeg`) with tighter bounds for a bubble: at most 160 px on each side and
12,288 decoded bytes, at most 4 thumbnails on a page and 32,768 decoded bytes
together, so half the 65,536-byte page stays for its text. A malformed or
oversized thumbnail is an invalid page, never a missing image. The glasses draw
it inside the bubble above the text at its own size, scaled down only when the
bubble's width cannot hold it; a message whose `text` is empty is its
thumbnail alone. A page carrying thumbnails is sized like any page: above
3 KiB it needs the SPP data plane.

Negotiation is the bundle's: both hubs announce at least `launcherInteractiveVersion: 5`
for these fields and the pair runs the lower version. The phone strips `tools`, `layout`, the
three labels and every `image` from pages and result replacements before
forwarding to glasses below v5; the SDK does the same before sending to a pair
below v5 (`supportsComposerTools()`), so such a page still shows with the
default bar and text-only bubbles. The glasses ignore the same fields unless the
negotiated version is at least 5. No exact-match tier version changes.

### Image pages (bundle v6)

Version 6 adds `template: image` to the existing page envelope. Its body is
`{image: {encoding, width, height, data}, caption?}`: one `jpeg` or `mono1`
`LauncherArtwork`, using base64 `data`, no URI, URL fetch or cross-owner asset.
Each decoded edge is 1..512 px. Base64 decodes to at most 36,864 bytes (36 KiB),
with at most 49,152 encoded characters. JPEG header dimensions must match the
declared dimensions; MONO1 has exactly `ceil(width * height / 8)` bytes, packed
row-major, MSB first. Caption is at most 240 UTF-16 units; the envelope title
remains at most 48. The whole page, and a whole result with its replacement,
still fit 65,536 UTF-8 bytes. This leaves about 16 KiB around a maximum-size
JPEG for caption, metadata and actions. The existing covers and bubble
thumbnails keep their smaller contextual limits. The existing 3 KiB CXR control
threshold applies: larger pages require SPP, with no queue or reconnect replay.

Actions such as `send-photo`, `retake` and `cancel` are ordinary `plugin` page
actions under the existing owner/revision/visible-lease/fresh-contact rules.
No new action type is introduced; in particular an image action is never an
alternative route to `compose.send` or to a text draft. A preview alone never
authorizes a send. Full image rendering is a glasses implementation step.

Both hubs announce `launcherInteractiveVersion: 6`; the pair runs the lower
version. `IMAGE_PAGES_VERSION` is 6 and SDK `supportsImagePages()` checks that
pair. The phone validates a v6 image body before compatibility conversion.
Below v6, the phone and SDK replace image pages (including result replacements)
with a `summary`: "Image preview unavailable", update guidance and optional
caption, same correlation/title/revision/live, no image bytes and an empty
actions array. No hidden photo action stays invocable. This fallback is
deliberate compatibility conversion; an unsupported template is still never
decoded as a different body. `pageSessionVersion` stays 1, API stays 3, and no
new grant, receive prefix or bus route is added.

### Row icons and pages-only applications (bundle v7)

Version 7 lets a row carry its own mark and lets a page provider live in
Applications without a full app. Nothing here adds a capability, a path a
plugin may send, or a way to open an immersion.

A row of any template with `items` may carry `icon`: the "Detailed covers"
artwork object restricted to `mono1`, at most 32 px on each side (128 decoded
bytes), base64 `data`, no URI. The glasses draw it left of the label in the
row's tone, grey at rest and phosphor when selected, exactly as a glyph; `1`
bits are the mark and `0` bits transparent. A `jpeg`, oversized or malformed
icon is an invalid page, never a missing icon; an explicit `null` is no icon.
A hub-authored local row keeps the hub's own mark. The whole page still fits
65,536 bytes.

A plugin that declares pages and `com.anezium.rokidbus.plugin.LAUNCHABLE`
`false` has no immersion to open: the phone refuses `/launcher/open` for it as
before, and from v7 still lists it in `/launcher/list` with `launchable: false`
and its `pageSessionVersion`. The glasses list such an entry in Applications
as a row that opens `<id>:main`, give none of its pages the hub's `Open app`
row, and give its activity card no `Open app` slot; the classic launcher and
the glasses' own settings list skip it. Older glasses read every entry as a
full app, so the phone withholds pages-only entries from glasses below v7 and
sends the list again when the negotiated version changes.

Both hubs announce `launcherInteractiveVersion: 7`; the pair runs the lower
version. `ROW_ICONS_VERSION` is 7 and SDK `supportsRowIcons()` checks that
pair. The phone strips every row `icon` from pages and result replacements
before forwarding to glasses below v7; the SDK does the same before sending
to a pair below v7, so such a page still shows with plain rows. The glasses
ignore `icon` unless the negotiated version is at least 7. No exact-match
tier version changes.

### Typed actions

`typed` is an optional object on a page action (`kind: plugin`) or an activity
action. It states what the action means as an explicit desired state, never a
toggle:

| `typed` | Family | Quick-eligible |
|---|---|---|
| `{"type": "setChecked", "checked": true}` | `checklist` | yes |
| `{"type": "media.previous"}`, `media.play`, `media.pause`, `media.next` | `media` | yes |
| `{"type": "compose.send"}` | none | never |

Play and pause are separate desired states bound to the visible revision. A
`compose.send` action is reached only through a conversation's composer. On a
page, an unknown type leaves an ordinary confirmed action; on an activity only
`media.*` is allowed. The hub keeps its own copy and hands it to the provider;
it never takes a type from the glasses.

### Quick-action policy

- A plugin declares the families it offers in descriptor metadata
  `rokidbus.plugin.quickActions`, comma-separated (`checklist`, `media`; unknown
  values ignored; conflicting entries declare none). It is not a capability and
  never invalidates the plugin or its grant.
- The retained per-plugin approvals still control quick wire mode. Plugin access
  no longer offers quick-action switches: every launcher action runs on a tap.
  Nothing is approved by default, a newly declared family is never grandfathered,
  and revoke, disable, uninstall or a signer change clears the approvals. The
  stored policy and phone validation are unchanged; a removed approval rejects
  pending quick invocations at once.
- The phone stamps `hubQuick: true` on a page or activity action only when its
  type is quick-eligible and its family approved, after deleting any
  `hubQuick` a plugin supplied, and sends `/core/policy/quick-actions`
  `{revision, approvals: {pluginId: [family]}}` to the glasses on link-up and on
  every change.
- The glasses use quick mode only when the bundle is negotiated, the
  action is stamped, the latest policy approves its family for the owner, and
  the fresh-contact rule holds; otherwise the same tap invokes in confirmed
  mode. The phone checks again at invocation; the glasses check is never the
  only gate.
- Untyped actions, deletes and external effects use confirmed mode on a fresh
  tap. Immersion and `Open app` rows launch directly. `compose.send` is never a
  row or quick: only the conversation composer's deliberate Send reaches it.
  No plugin field can make itself quick.

### Launcher favourites

Launcher bundle v8 (`FAVOURITES_VERSION`). The owner pins up to four
applications to the root, under the activities, and orders them on the phone.

- The phone owns the list. It sends `/core/launcher/favourites`
  `{version: 1, revision, entries: [{kind: "plugin", id} | {kind: "app", package}]}`
  to glasses that announced v8 or later, on link-up and on every change. The
  list is whole and in the owner's order; `revision` only grows.
- A malformed list (wrong version, more than four entries, an unknown kind, an
  invalid plugin id or package, a duplicate) is refused whole and the glasses keep
  the previous one. Nothing is truncated.
- The glasses keep the latest list across restarts and resolve each entry
  against the Applications catalog when a session opens. An entry missing from the
  catalog (uninstalled, disabled, unapproved, a pages-only plugin whose pages are
  not negotiated) is simply not drawn. Membership and order are frozen with the
  root for the session, like every other stop.
- A favourite opens exactly as its Applications row does: a pages plugin's main
  page, an immersion plugin's launch, or a native app's launch, each on a fresh
  tap.
- This is a hub-to-hub control under `/core/`. No plugin capability sends or
  reads it.

### Row sections (bundle v9)

Version 9 lets a row open a group of rows. Nothing here adds a capability, a
path a plugin may send, or a new template.

A row of any template with `items` may carry `section`: a string of at most 40
UTF-16 code units. The glasses draw it as a section caption (mono, muted)
directly above that row. The caption is not an entry: the selection, its
`n/m` trail and the hint count only the rows, so a list whose first row opens
`PINNED` still starts its selection on that row. A `section` that is not a
string, or is longer than 40, is an invalid page; a blank one draws no caption.

Both hubs announce `launcherInteractiveVersion: 9`; the pair runs the lower
version. `ROW_SECTIONS_VERSION` is 9 and SDK `supportsRowSections()` checks
that pair. The phone strips every row `section` from pages and result
replacements before forwarding to glasses below v9; the SDK does the same
before sending to a pair below v9, so such a page shows the same rows in the
same order without captions. The glasses ignore `section` unless the
negotiated version is at least 9. No exact-match tier version changes.

### Fresh contact

An Enter that would cause an effect (a quick or confirmed plugin action, an
activity command, the composer's Send or one of its tools, an app launch
including native apps and
Camera in Applications) is accepted only if its press began strictly after the
focused target was displayed: after the host's
draw acknowledgement of the frame that showed that focus. A new revision, a new
selection, a panel or a focus mode each reset it. The press start is the
touchpad contact-down time paired with that Enter, or the ring tap's down time.
A rejected Enter is absorbed silently.

### Route geometry

The `follow` and `overview` of a `route` page and the payload of
`/activity/geometry` share one schema:

```json
{
  "spanMeters": 400,
  "paths": [
    {"role": "street", "points": [0, 500, 1000, 500]},
    {"role": "completed", "points": [500, 1000, 500, 700]},
    {"role": "route", "points": [500, 700, 500, 500, 800, 500]}
  ],
  "labels": [{"text": "Rue de Rivoli", "x": 620, "y": 480, "priority": 0}],
  "position": {"x": 500, "y": 700, "quality": "live", "fixAgeS": 1},
  "turn": {"x": 500, "y": 500},
  "destination": {"x": 800, "y": 500},
  "stops": [{"x": 300, "y": 400, "label": "A"}],
  "attribution": "© OpenStreetMap",
  "anchor": {"frame": 41, "x": 12345, "y": -6789}
}
```

- The frame is north-up in a local metric projection, 1,000 units spanning
  `spanMeters` (above 0, at most 50,000); the hub rotates it for heading-up
  views. Every coordinate is an integer from 0 through 1,000.
- `paths`: at most 24, each of role `street`, `major`, `route`, `completed` or
  `stop`, with at least two points as flat `x0, y0, x1, y1, …` pairs, and at most
  1,024 points in total.
- `labels`: at most 4, text at most 24 characters, priority 0 (most important)
  through 3. `stops`: at most 4, label at most 4 characters.
- `attribution`: optional, 1 to 40 printable characters crediting the source
  of the `street` and `major` paths. The glasses draw it in the bottom-right
  corner of every map size. Providers requiring that credit must gate street
  data on the separately negotiated `RENDERED_MAP` bit below; older hub pairs
  keep route-only guidance because they cannot guarantee preservation and display.
- `anchor`: optional. `x` and `y` are integer decimetres (at most 100,000,000
  either way) from a point that stays put for every geometry sharing the
  integer `frame`, along the frame's own axes, to the frame's centre. Two
  geometries of one `frame` and one `spanMeters` differ only by where they are
  centred, so the glasses glide the map and the wearer from one to the next
  over the time between them instead of jumping, and ease the heading the same
  way. A new route, or anything that moves that point, takes a new `frame`;
  without an anchor, a geometry is drawn where it says at once. Older hubs
  ignore it.
- `position.quality`: `live`, `stale` (the last fix, with its age in
  `fixAgeS`) or `none` (no position; any coordinates are ignored).
- The serialized geometry is at most 16 KiB. Anything outside the schema is
  refused, never clamped.
- Providers clip with Liang-Barsky, never by clamping vertices, to a window
  that covers the rotated viewport. With a degraded position the hub draws
  north-up, a dashed route and a dot without an arrow, and prefixes distances
  with `~`.

### Rendered map feedback v1

`BusCapabilityBits.RENDERED_MAP` (`1 << 17`) means both in-map attribution and
rendered-view feedback v1. Each hub advertises its own bit in `features`;
the phone exposes it to approved plugins only with the launcher bundle, the
glasses' bit and authenticated SPP up. Generic launcher support is insufficient.
Rendered-map negotiation is cleared when that authenticated session is lost or
replaced, independently of retained launcher support. Until a fresh peer
announcement, the replacement connection exposes no rendered-map capability.
Announcements retain their originating SPP session or current CXR generation;
callbacks captured before retirement cannot seed support for its replacement.
Old phone/new glasses and new phone/old glasses therefore remain route-only
for Navigation's OSM data. The old launcher fallback is unchanged.

`/map/rendered` is a hub-generated, owner-scoped direct callback, never a
plugin send path or receive prefix. It grants no `/core/*` access. The glasses
send immediately over authenticated SPP, without a reconnect queue, only after
the real map renderer draws a fully visible, attached map. A render heartbeat
requests another draw every 2 seconds while that view exists; the timer itself
does not renew authorization. Text, automatic collapse, hidden foreground
policy, an absent map, page Commands, frame cover, detach and window hiding
produce no positive feedback. A covering notice suppresses feedback. Follow
and Overview are reported only when selected; both can authorize tiles only
when independently drawn maps exist.

The hub-to-hub payload has `kind` (`ambient` or `page`), `id`, `revision`,
`view` (`follow` or `overview`), `visible` (boolean), and an opaque `token`
(1..64 printable characters). Ambient authority additionally has `seq`, with
`id` equal to the phone-stamped activity surface id and `revision` equal to
the forwarded geometry revision. Page authority additionally has
`sessionGeneration`, `frameIndex` (1..5) and `requestId`, with `id` equal to
the page id and `revision` equal to the accepted route page revision. The phone
checks the live owner/sequence/geometry or accepted request/frame/revision,
unexpired page lease, grant and single current registration. A negative event
may revoke its exact token after an intervening revision of the same owner.

Only `{pluginId, kind, token, view, revision, visible, leaseMs: 5000}` reaches
that owner's SDK, plus `pageId` for page feedback. Revision identifies the
owner's accepted page or forwarded activity geometry. Session/frame/request
authority and other owners' identities never reach a plugin. An absent or
malformed publication identity fails closed. A consumer correlates this
acknowledgment to the footprint of that exact publication; a view enum alone
never authorizes a new area. A throttled, refused or undrawn replacement
authorizes no new footprint. No tile keys are accepted from a feedback sender.
There are at most two SDK slots, ambient Follow and one selected page view.
A new token/view replaces its slot; an old token's hide cannot clear its
replacement. Unknown, absent, malformed or expired feedback fails closed.
SPP loss, registration reset, end/close and page hide clear applicable slots;
expiry is checked on read. Consumers must re-check before every network request
and cancel work when demand disappears, including expiry; Navigation schedules
one deadline for the earliest SDK slot, independently of its guidance tick.
Feedback never opens
a plugin, binds a provider, starts a journey or extends any existing lease.
Stable renewals reconcile demand and expiry without revising the page they
acknowledge. A same-view content revision replaces its acknowledgment after
drawing, without an artificial hide; actual Commands, hiding and removal revoke it.

### Composer capture (`/core/compose/*`)

The composer is glasses-owned and generic: one global draft in glasses memory
(`{ownerPluginId, threadKey, destination, recipient, text, state}` with `state`
`ready`, `unconfirmed` or `authorityLost`), never persisted. Its capture engines
are hub-to-hub only; no plugin capability unlocks them. Each capture has a fresh
`captureId` of 8 to 64 letters, digits, `_` or `-`; a message for any other id
is stale and ignored. Text is at most 1,000 UTF-16 code units; a recognizer
result beyond that is cut before sending.

| Path | Direction | Payload |
|---|---|---|
| `/core/compose/dictate/start` | glasses → phone | `{captureId, language?}` |
| `/core/compose/dictate/partial` | phone → glasses | `{captureId, text}` |
| `/core/compose/dictate/final` | phone → glasses | `{captureId, reason, text?}` |
| `/core/compose/dictate/stop` | glasses → phone | `{captureId, cancel}` |
| `/core/compose/type/start` | glasses → phone | `{captureId, initialText, maxChars}` (1..1,000) |
| `/core/compose/type/text` | phone → glasses | `{captureId, text}` |
| `/core/compose/type/done` | phone → glasses | `{captureId, committed, text?}` |
| `/core/compose/type/finish` | glasses → phone | `{captureId}` (tap) |
| `/core/compose/type/cancel` | glasses → phone | `{captureId}` (BACK) |

Dictation runs the hub speech engine on the glasses PCM only, with no phone
microphone fallback. `reason` is `completed`, `cancelled`, `no_speech`, `busy`,
`mic_unavailable`, `link_lost` or `error`; only `completed`, with non-blank
text, yields a draft, and every other reason shows `Glasses mic unavailable` /
`use Type` and focuses Type. `stop` with `cancel: false` finishes, with
`cancel: true` cancels. Typing opens the phone's keyboard prompt (directly when
possible, else as a heads-up, which needs the notification grant only from
Android 13) and never starts the glasses microphone; when neither can come up the
phone ends the capture at once with an uncommitted `type/done`. A commit
carries its text, and an empty committed text is the only explicit discard. A
link loss during a capture cancels it and keeps the previous draft.

Send is offered only while the current page is a live conversation whose
`threadKey` and owner equal the draft's and whose composer is `replyable`, and
only for a fresh focus that keeps the fresh-contact rule. The page may rename
the three buttons, hide Dictate or Type and add its own tools beside them
(bundle v5, "Composer tools and message thumbnails"); none of that changes
what Send does or when it exists. `done` hands the draft
off (`handed to the app`) and clears it. The glasses keep the sent text on the
frame it was sent from until that page carries the reply. Copies are counted,
never matched by id or place: the page carries it once it shows more `ours`
messages with the same text, spacing aside, than it showed when the reply was
sent plus the earlier replies in that text still waiting there, counting from
the oldest message shown then that it still shows (older history added above
it is never a copy). A message may take another id (Relay replaces its record
of a reply with the app's copy) and identical replies' copies may come in any
order. A reply is never hidden before a copy is shown for it; a provider that
drops earlier `ours` messages in that text (a bounded log) can leave a reply
drawn twice until its frame ends. Other messages never end it; the frame
closing, an answer from another provider registration, or the owner's purge or
invalidation does. A page carrying an unconfirmed reply shows it instead of the
draft's bubble; the draft stays, for Type only. `authority_lost`, `replyable: false`,
a withdrawn event for the draft's thread, or the page going away keeps the text
but never sends it as is. `stale` keeps the draft and needs a new Send on the
new revision. A `rejected` send is shown unconfirmed too, unless its code is
`not_sent`, which keeps the draft sendable. No result in time shows
`unconfirmed · check on the phone`, keeps the text and focuses Type next. Nothing is retried or resent on reconnect, and
the draft never goes to another recipient.

### Ambient preferences (`/core/ambient/*`)

Launcher bundle v4 adds optional activity `eventKey` on start and update, at
most 64 printable characters. Omission in a patch retains the key; explicit
null clears it without announcing an event. A changed non-null key identifies
a real event independently of `significant`, priority, wake-display and
command identity. The SDK and phone strip it for peers below v4. A live initial
start may present once; canonical reconnect resends with an already-seen key
do not restart it. Never use a changing clock or transport revision as a key.

The trusted policy additionally carries the user's Floating Activities
choices, which drive the island, as `activityDisplays: {pluginId:
{mode, durationMs}}`, at most 64 entries, with modes `automatic`, `persistent`,
`home`, `events`, `hidden` and duration 3000, 5000 or 10000 ms (default 5000).
Unknown mode values drop that entry; invalid ids, shapes, durations or bounds
reject the snapshot. Omitted maps retain the legacy automatic behavior.
Choices are phone-owned and scoped to the currently approved signed plugin.
They are purged with its grant and sent on changes and link-up. No plugin can
write this policy or choose a duration through activity content.

`events` shows a compact island for a changed event key or a significant
update, then animates it away. Ordinary updates do not extend that deadline.
`persistent` keeps the existing form over home and apps; `home` shows it only
on home; `hidden` leaves the activity in the collection without an island.
`automatic` preserves foreground app rules. Camera, Nexus session visibility
and per-app `nothing` override all modes. Offline snapshots start no event.
Temporary entries consume no resident corner after expiry, do not change
collection priority, and retain their card and destination. Presentation
expiry is not activity end and does not use `maxDurationMs`. The Classic launcher keeps
its prior display behavior. For older glasses, event/home choices downgrade
to hidden owners; the SDK settings link does not silently change a choice.

- Per-owner island size `text`, `minimap` or `panel` (absent: the hub's
  automatic choice). The phone stores it and is authoritative. A glasses edit
  applies locally at once and is sent as `/core/ambient/sizes/set`
  `{ownerPluginId, size}` (`size` null returns it to automatic); edits made
  offline are queued, latest per owner, and sent before the next phone snapshot
  is applied. The phone broadcasts the whole map, `/core/ambient/sizes`
  `{revision, sizes: {pluginId: size}}`, on link-up and on every change. The
  full-map excursion never writes a size.
- Per-app foreground mode `residents`, `signals` or `nothing`, edited on the
  phone's Native apps page and sent as `/core/ambient/policy`
  `{revision, modes: {package: mode}}`. Home gets `residents` and an app the
  policy does not name gets `signals`. A glasses foreground resolver
  (accessibility window events, with Nexus overlays and input methods excluded)
  tells home from apps; over an app the hub caps islands at `text`. Islands stay
  passive, and native apps and surfaces keep their input.
- Per-plugin "Float over the glasses", on the phone's Plugin access page (on by
  default), stored with that plugin's other activity choices and dropped with
  its grant. The policy carries the plugins turned off as `hiddenOwners:
  [pluginId]` (at most 64; absent from an older phone, ignored by older
  glasses, both meaning every plugin shows). The phone refuses to turn a 65th
  plugin off, so every switch that says off is in the list and none is dropped
  to fit. The row says it needs the new launcher and names the Classic launcher when that is
  the phone's launcher choice. The phone sends the list with the policy
  on link-up, on every change and when such a plugin's grant goes. On the
  glasses such an owner gets no island (no chip, panel, flare or display wake,
  over the home or any app) and its held pin is not drawn; its collection entry,
  card, pages and notices are unchanged, it stays the collection's primary when
  it is, and the other owners' islands expand in its place. Turned back on, the
  current island and the held pin show again without the plugin sending.
- These preferences apply only to the `SESSION` launcher over a phone whose last
  announcement negotiated the bundle (a link loss keeps them, as it keeps the
  backend). With an older phone or the `LEGACY` backend, islands are presented
  as before the bundle: automatic sizes, no foreground mode, an app in front
  treated as the home. Stored preferences stay for the next `SESSION` use.
- A value this build does not know drops that entry, leaving its default.

### Launcher backend

`PhoneHubCapabilities.launcherBackend` is `session` or `legacy` when the user
chose explicitly on the phone, and absent otherwise. The glasses resolve it as:
the phone's explicit choice, then the glasses' stored `launcher.backend`, then
the default. The default is `SESSION` when the phone's **last** capabilities
announcement negotiated the launcher bundle, and `LEGACY` before any
announcement, for an older phone and for an invalid version. The glasses persist
only that negotiated version and the phone's choice, with no peer identity; a
link loss re-resolves nothing, so an outage never switches or closes the open
launcher, and only a new announcement changes the default. `LEGACY` stays the
rollback through either explicit choice, and no setting is reset. The exported
backend receivers require `android.permission.DUMP`, which adb shell keeps.

## Camera contract

The generic camera contract is available only to an installed plugin whose exact
package, descriptor ID, and signing digest have an approved, enabled `camera`
grant. Installation or a shared signer alone never grants access.

### One-shot snapshots from pages

`/camera/snapshot/request` is a phone-local, authenticated `camera`-gated
request carrying `{version: 1, requestId}` (envelope id is the request id).
`NexusSnapshotSession.capture()` / `nexusSnapshotSession` use this existing path.
An open immersion or foreground surface is not required: a plugin bound for a
visible page may capture from a `plugin` page action, without `PLUGIN_OPEN`.
The normal route policy, exact enabled signer-bound grant, and skill-only lease
restrictions still apply; page visibility grants no camera permission.

The phone shares busy exclusion with live camera sessions and other snapshots,
requires the CXR link, and performs its bounded capture asynchronously. It
delivers a JPEG on `/camera/snapshot/result` as Binder binary, with
`{version: 1, type: snapshot, requestId, pluginId, mimeType: image/jpeg,
sizeBytes, width, height, quality}`; failures arrive on
`/camera/snapshot/error` with `{version: 1, type: error, requestId, pluginId,
code, message}`, code `BUSY`, `LINK_DOWN`, `CAPTURE_FAILED` or `TIMEOUT`.
Replies are owner-scoped direct callbacks, without receive prefixes, never
broadcast. The phone stamps plugin identity, and no photo enters the page
until the plugin has resized/recompressed its preview to the v6 budget.

A page action still has eight seconds. Start capture and return `done` promptly
with a higher-revision live `summary` saying Capturing; when ready, publish a
still newer `image` page against the same current request while it remains
visible and leased. The capture may finish after the action deadline: it is a
live revision, never a late second result. Cover, close, refresh, expired lease
or registration loss cancels/discards page work. No polling or retry and no
automatic send: the wearer must choose the preview's Send action separately.

### Live camera sessions

The continuous video stream is out-of-band. During a
session the glasses encode the camera as H.264 and serve it over a link
negotiated by `/camera/link/offer`; the consumer plugin joins with the
credentials it carries, decodes on the phone, and runs its processing (Lens:
ML Kit OCR + translation) there. Frozen captures ride the same link as full
JPEGs, with `/camera/freeze/image/chunk` over SPP as the fallback when the
link is down.

The link has two modes, chosen by the phone from its own Wi-Fi state at
session start (`PhoneLensTransportModePolicy`) and carried in the offer's
`mode` field:

- `p2p` (default when the field is absent, for backward compatibility): the
  glasses are Group Owner of a Wi-Fi Direct group; the phone joins it.
- `lohs_reverse`: used when the phone's own Wi-Fi is off (it cannot enable its
  own Wi-Fi from user-space). The phone hosts a `LocalOnlyHotspot` itself and
  sends a reverse offer; the glasses enable their Wi-Fi (self-arm command
  bridge, falling back to the accessibility automator) and join the phone's
  hotspot by credentials, then connect as the TCP client — the transport
  roles invert, but `CameraLinkProtocol`'s wire framing is unchanged either
  way. The glasses skip Wi-Fi Direct group setup entirely when they already
  know (from the phone's last capabilities announcement, see below) that
  `lohs_reverse` is likely, falling back to the normal `p2p` startup after a
  bounded wait if no reverse offer arrives (`CameraLinkStartupPolicy`).

Glasses to phone:

- `/camera/session/state` carries `sessionId`, `state` (`opened` or `closed`),
  and, when opened, `config` with `width`, `height`, `fps`, and
  `protocolVersion`. Optional boolean `sppKeyFrameV1` advertises support for
  single-frame pulls when `CAMERA_FROZEN_SPP` is available.
- `/camera/link/offer` carries `sessionId`, `ssid`, `passphrase`, `port`,
  `token`, `goIp` (required for `p2p`, absent for `lohs_reverse`), and two
  fields that default when absent for backward compatibility: `mode` (`p2p` or
  `lohs_reverse`) and, for `lohs_reverse` only, `security` (`open`, `wpa2_psk`,
  or `wpa3_sae` — the phone's actual `LocalOnlyHotspot` security type, so the
  glasses associate on the first attempt instead of a rejection-then-retry).
  This same path carries the reverse offer in `lohs_reverse` mode (phone to
  glasses) — the envelope shape is identical, only `CameraLinkOfferContract`'s
  `mode`/`security` fields and the missing `goIp` distinguish it.
- `/camera/freeze/image/chunk` carries the raw SPP frozen-image fallback as
  binary chunks.

When both endpoints support it, the approved consumer may request a single
preview over `/camera/link/offer` while Wi-Fi video is unauthenticated. The
request contains `mode: "spp_keyframe_v1"`, the current `sessionId` and a
unique `pullId` (1-64 characters). The binary SPP response echoes those
fields and carries exactly two consecutive `CameraLinkProtocol` packets,
`VIDEO_CONFIG` and one key `VIDEO_FRAME`, at most 192 KiB combined. Only the
current outstanding pull is eligible. The glasses accept at most one pull
every two seconds while live and in the foreground. Frozen capture and
authenticated Wi-Fi video take precedence. No request means no preview.

Phone to glasses:

- `/camera/freeze/result` carries processing results for a frozen frame.
- `/camera/overlay` carries structured live-view overlay content; each item may include an
  optional string `id` (at most 64 characters) for stable live-item reuse.

The protected camera set contains exactly six paths: `/camera/session/state`,
`/camera/link/offer`, `/camera/freeze/result`, `/camera/freeze/image/chunk`,
`/camera/freeze/image/ack`, and `/camera/overlay`. The phone hub itself may send
or receive them; an external principal may receive session state, link offers,
and frozen-image chunks and may send freeze results and overlays only after the
current signer-bound `camera` grant is checked. `/glasses/wifi/request` is a
separate trusted path carrying `{enabled: Boolean}` for hub-owned camera Wi-Fi
changes; untrusted callers are rejected. The glasses hub applies a Wi-Fi enable
through the self-arm command bridge first (silent, nonce/replay-checked keyed
SHA-256 requests to a persistent shell-uid helper) and falls back to the
accessibility automator's Wi-Fi toggle; when the hub turned Wi-Fi on for a
session, it schedules a silent disable 40 s after the session closes. Camera-session open binds the selected
consumer with important process priority, sends `/system/plugin/open`, and
forwards the opening state and subsequent offers. The matching close state sends
`/system/plugin/close` and unbinds. Link loss, grant revocation, package removal,
binder death, and registration timeout perform the same idempotent teardown.
Duplicate and stale open/close events are ignored by `sessionId`.

In the phone-to-glasses capability direction, bit `4` is
`CAMERA_CONSUMER_READY`, bit `8` is `CAMERA_FROZEN_SPP`, and bit `16` is
`CAMERA_LOHS_REVERSE_REQUIRED`. The phone
hub sets readiness while at least one installed camera principal has an
approved, enabled `camera` grant; it adds `CAMERA_FROZEN_SPP` while that
consumer receives frozen chunks and SPP is live, and it adds
`CAMERA_LOHS_REVERSE_REQUIRED` whenever its own Wi-Fi is off (re-announced
immediately on the phone's own Wi-Fi state changes, not just on grant/package/
link changes, so the glasses learn it as early as possible — ideally before a
camera session even starts, letting them skip straight to the `lohs_reverse`
startup path instead of standing up a Wi-Fi Direct group that would only be
torn down). Grant, package, and link changes recompute the bits. Bit `1` is
retired and is no longer advertised by either hub.

## Photo sync contract (`/mediasync/*`)

Photo sync copies the captures the native camera button writes to the glasses'
`/sdcard/DCIM/Camera` into the phone gallery, under `Download/Hi Rokid/` with the
original filenames (the same MediaStore bucket Hi Rokid's own manual imports land
in). Every `/mediasync/...` path is protected: it requires an approved, enabled
`mediasync` grant, and the grant is also the *consent* — the hub engine stays
dormant until at least one approved plugin holds it.

**Transport: the Bluetooth bus itself.** Bytes ride in `BusEnvelope.binary`, the
same SPP binary frame the HUD image channel uses, so there is no separate data
plane to negotiate and photo sync needs no Wi-Fi at all. Measured ceiling is
~64 KiB per ~180 ms (~0.36 MB/s): a photo takes 4-5 s, a video minutes. That is
the deliberate trade — photo sync is a passive, charge-anchored background
feature, so it may be slow, but it must never be fragile and must never crowd out
whatever else the link is carrying. (The Wi-Fi Direct transport v1 started with
was abandoned; the hardware findings are preserved at the end of this section.)

Plugin-facing paths:

| Path | Direction | Payload |
|---|---|---|
| `/mediasync/status` | hub → plugin (receive-only) | `MediaSyncStatusContract`: `state` (`idle`/`preparing`/`transferring`), optional `blocker`, `syncMode`, `deleteAfterSync`, `progress`, `history` (≤ 8 runs), `syncedTotal`, optional `deletionSupported` |
| `/mediasync/settings` | plugin → hub | partial update `{version, syncMode?, deleteAfterSync?}`; an empty request is a refresh, answered with a `/mediasync/status` push |
| `/mediasync/now` | plugin → hub | `{version}`; relays a manual trigger to the glasses |

Hub-to-hub paths, rejected outright when a plugin tries to originate them
(`isHubOnlyMediaSyncPath`): `/mediasync/config` (phone → glasses: `syncMode` and
`consented`), `/mediasync/config/request` (glasses → phone), `/mediasync/trigger`
(phone → glasses), `/mediasync/state` (glasses → phone), and the data plane under
`/mediasync/xfer/…`.

**Sync modes.** `syncMode` is one of `always` (auto whenever the link is up and
captures are pending), `charging` (auto only while the glasses charge — the
default) and `manual` (no auto triggers). "Sync now" works in every mode, at any
time. Triggers are evaluated glasses-side as one pure policy
(`MediaSyncTriggerPolicy`): charging edge, bus connect, **new capture** (a
debounced `FileObserver` on the capture directory), or manual — each gated on a
non-empty stable catalog, no live camera session, and glasses storage access.

A capture only enters the catalog once two scans at least 3 s apart agree on its
size and mtime *and* the mtime is at least 5 s old, so an in-progress video
recording can never be transferred.

**The data plane** (`/mediasync/xfer/…`, `MediaSyncTransferContract`): the phone
pulls. It asks for the catalog, diffs it against its ledger, then requests one
file at a time **with the byte offset it already holds**, and acks each file only
after the bytes are staged, hashed against the trailing whole-file SHA-256 and
published out of `IS_PENDING`. Partial files are staged in the hub's private
storage rather than into the pending MediaStore row — the staged file's length
*is* the resume offset, so there is no second bookkeeping to drift, and a
multi-minute video survives interruption instead of restarting.

**The politeness layer** is the heart of the feature, because the link is shared:

- Chunks are 32 KiB (half the image channel's proven 64 KiB), which halves how
  long any other message can sit behind ours, for ~0.4% header overhead.
- **Windowed acks, because the transport acknowledges too early.**
  `SppServerManager.send` returns once the frame reaches the socket, not once it
  reaches the air — measured on device as a ~41 ms enqueue cadence against a
  ~90 ms wire time per chunk. The kernel queue therefore ran several chunks deep,
  which broke two things at once: `FILE_END` (control channel) overtook chunks
  still queued on SPP so the receiver verified a short file, and the politeness
  layer was pacing *enqueues* while the radio kept draining a backlog for seconds
  after a yield or an abort. The receiver now acks its staged offset every 2
  chunks (`/mediasync/xfer/file/progress`), the sender may run at most
  `ACK_WINDOW_BYTES` (128 KiB, four chunks ≈ 360 ms of air time) ahead of the
  last ack, and **`FILE_END` is sent only once the whole file is acked** — so
  `staged == expected` holds before the terminator is even written, and the
  staged/expected log line at verification is an invariant check rather than a
  diagnostic. Ordering guarantees per message type are documented in
  `MediaSyncTransferContract`.
- Before every chunk, `MediaSyncPolitenessPolicy` is consulted: a live camera
  session aborts the session outright, a dropped link ends it, foreign traffic
  seen in the last 400 ms yields for 1.5 s, and otherwise a chunk goes out
  followed by a 40 ms idle gap. "Foreign" is every envelope crossing the link in
  either direction whose path is not `/mediasync/xfer/…`, tracked by
  `MediaSyncTrafficMonitor` from both hubs' send and receive paths.
- Everything a pause interrupts is resumable, and status pushes are themselves
  throttled (per file, otherwise at most every 2 s) so reporting never floods the
  link the transfer is being careful with.

Delete-after-sync is opt-in and off by default. The phone carries the flag in
each file ack; the glasses attempt `File.delete()`, then a MediaStore delete,
then the command bridge, and report `deleted`, `already_gone`, `not_permitted` or
`failed`. The first two routes are refused on this hardware — the capture belongs
to the camera app and scoped storage yields only to an all-files grant or an
interactive consent dialog a headless hub has no screen for — so the bridge's
`delete_capture` is what actually removes the file: a shell-uid process may, and
the name is re-validated there against a fixed capture directory rather than
trusted. When the bridge is absent the outcome stays the honest `not_permitted`,
which surfaces as `deletionSupported: false` in the status rather than being
silently swallowed. Adding another privileged command follows the recipe in
`docs/SELF_ARM_ONBOARDING.md`.

Because the `:camera` process can die without ever sending `closed`, the main
process reconciles a stale session lazily: the moment a sync would skip with
`camera_active` it checks whether a `:camera` process actually exists and, only
if it provably does not, releases the flag and re-evaluates. An unreadable
process list counts as "still alive" — an unknown answer must never cancel a real
camera session.

A glasses hub restart wipes its in-memory consent while the CXR transport keeps
running, so the phone would see no edge on which to re-push it. The glasses
therefore ask (`/mediasync/config/request`) on engine start and on every link-up,
and the phone also re-pushes config whenever the glasses re-announce
`/system/hub/capabilities`. Fail-closed throughout: no consent, no sync.

### Wi-Fi Direct on this hardware — findings (not used by photo sync v1)

Photo sync originally moved bytes over an app-owned Wi-Fi Direct group, and that
transport was abandoned after three stacked ROM landmines. None of this affects
photo sync any more, but it will bite any future P2P feature on these glasses:

1. **Config-based `createGroup` is rejected** (caller-chosen SSID/passphrase),
   `reason=0`. The camera link only ever works here through the no-config
   `createGroup(channel, listener)` overload, taking framework-generated
   credentials. Any P2P feature needs that fallback, not just the builder.
2. **The P2P framework powers up lazily and drops when idle.** It came up ~288 ms
   *after* station Wi-Fi in measurement, and `createGroup` into
   `P2pDisabledState` returns `reason=0` even with station Wi-Fi on, location on
   and no existing group. Creation must be gated on the
   `WIFI_P2P_STATE_CHANGED_ACTION` → `WIFI_P2P_STATE_ENABLED` broadcast, never on
   `isWifiEnabled`.
3. **Background callers need the location appop, not just the permission.**
   `FINE_LOCATION` granted is not enough: the appop mode is `foreground`, so
   `WifiP2pService` rejects `createGroup` from a background process with generic
   `ERROR`. Confirmed by the same call succeeding with the hub's activity in the
   foreground, and by `appops get FINE_LOCATION` showing a `rejectTime` matching
   the failures. The camera link never hit this because `CameraActivity` is always
   foreground while it creates its group. `appops set <pkg> FINE_LOCATION allow`
   (plus `COARSE_LOCATION`) is the lever.
4. Even with all three addressed, a final probe still returned `reason=2` (BUSY).

Because framework-generated SSIDs make prefix-based ownership meaningless, such a
feature must also never remove a group it did not create — the camera link's
parked group (kept ~40 s so warm reopens cost 1.4 s instead of 5-7 s) is
indistinguishable from a stranger's.


## Wireless ADB control v1

Wireless ADB exposes Android's real ADB-over-Wi-Fi transport to one authenticated
phone plugin without giving that plugin a shell or letting it drive Settings. The
route is available on phone and glasses hubs 1.3.0 or newer. The
plugin must be approved and hold the high-risk `wireless_debugging` grant before it
can send `/debug/adb/request`. The phone hub derives the principal from Binder,
discards caller-supplied identity and unknown fields, rebuilds the canonical request
with its verified `pluginId`, and forwards it to the glasses. The reply returns on
`/debug/adb/reply` with the same
envelope id and is delivered only to that owner; it is a direct reply and requires
no receive prefix.

Request payload:

```json
{ "version": 1, "action": "start_pairing" }
```

`action` is exactly one of `status`, `enable`, `start_pairing`,
`cancel_pairing`, or `disable`. Unknown versions and actions fail closed. Plugins
must use `WirelessAdbContract.request(action)` rather than hand-building payloads.
On glasses hub 1.4.1 or newer, `enable` and `start_pairing` turn the Wi-Fi radio
on when necessary and wait for a saved network before enabling ADB. They never
choose or configure a network. `disable` remains scoped to wireless ADB and does
not turn Wi-Fi off.

Every reply contains `version`, the hub-stamped `pluginId`, `action`, `success`,
`wifiConnected`, `enabled`, and `pairingActive`. It may also contain `host`,
`connectPort`, `pairingPort`, `pairingCode`, `expiresAtMillis`, `errorCode`, and
`message`. A successful `start_pairing` reply supplies a validated IPv4 address,
ports in `1..65535`, a six-digit code, and an expiry so the client can form:

```text
adb pair <host>:<pairingPort> <pairingCode>
adb connect <host>:<connectPort>
```

Stable v1 failure codes are `INVALID_REQUEST`, `HUB_NOT_READY`,
`WIRELESS_ADB_BUSY`, `UNSUPPORTED_ANDROID_VERSION`,
`DEVELOPER_OPTIONS_DISABLED`, `WIFI_ENABLE_FAILED`, `WIFI_REQUIRED`,
`PRIVILEGED_BRIDGE_UNAVAILABLE`, `NO_IPV4_ADDRESS`,
`PAIRING_CANCEL_FAILED`, `PAIRING_SERVICE_NOT_FOUND`,
`PAIRING_CLEANUP_FAILED`, `WIRELESS_DEBUGGING_STOPPED`, `DISABLE_FAILED`, and
`INTERNAL_ERROR`; a phone-to-glasses transport failure may instead preserve the
existing bus error code. `message` is display text, while `errorCode` is the
machine-readable branch.

The glasses trust only the current Wi-Fi network through a fixed privileged bridge
operation. No payload field is interpolated into a shell command. The hidden Binder
transactions are limited to the validated Rokid Android 12L/API 32 firmware; other
API levels return an unsupported-version failure. Nexus never logs or persists the
pairing code; only an explicit user copy action may place the generated command on
the Android clipboard. The two-minute deadline is persisted without the code so a
hub restart can still stop the temporary pairing service on time. `cancel_pairing`
clears that window, while `disable` also turns off the wireless debugging transport.
The hub clears its active state only after it observes a successful stop or a closed
transport. At expiry, a failed pairing-stop command triggers a fail-closed transport
disable; if both operations fail, the hub retains the session and retries instead of
reporting it inactive. Logs must redact the pairing code, BSSID, device identity,
and full reply payload.

## Assistant takeover v1

The `assistant` grant says a plugin *may* replace Rokid's assistant when the
assist button is pressed. The takeover switch says whether it *does* right now.
They are separate on purpose: the grant is the wearer's decision, made on the
phone with the plugin's identity in front of them; the switch is the everyday
choice, flipped from the glasses as often as from the phone, and a plugin must
be able to step back and step in again without ever touching its own grant — a
plugin can drop a capability, it must never be able to give itself one back.

The switch lives on the phone hub, because the phone is what the ROM notifies
on that button, and defaults to on. The hub reads it on every press: paused, it
leaves the native scene the ROM just opened alone and wakes nobody; on, it
behaves as before (native dismiss burst plus `ai_assist` open of the approved
plugin). Pausing never revokes anything; the plugin stays in the launcher and,
opened from there, listens at once (see the Assistant plugin).

A plugin holding the `assistant` grant may read or move the switch by sending
`/assistant/takeover/request` (phone hub 1.4.8 or newer; an older hub answers
`PLUGIN_NAMESPACE_DENIED`). The hub derives the principal from Binder, and the
reply returns on `/assistant/takeover/reply` with the same envelope id, only to
that owner: a direct reply, so it needs no receive prefix.

Request payload:

```json
{ "version": 1, "action": "set", "enabled": false }
```

`action` is `status` or `set`; `set` requires a boolean `enabled`. Anything
else fails closed with `INVALID_REQUEST`. Plugins use
`AssistantTakeoverContract` rather than hand-building payloads. Every reply
carries `version`, the hub-stamped `pluginId`, and `enabled` — where the switch
ended up, so a `set` doubles as a read. The switch is global: there is one
button, and one approved assistant at a time.

## Skills v1

Skills let one approved plugin (the provider) publish typed operations that
another approved plugin (the caller, in practice Assistant) invokes through the
phone hub. The provider keeps its domain logic, Android permissions, and data;
the hub discovers, authorizes, routes, and bounds every call. Skill traffic is
phone-local: it never crosses CXR or SPP. Plan 024 is the design record; this
section is the wire authority. Every limit below is a provisional constant in
`SkillLimits` and changes there first.

### Grants and declaration

Two descriptor grants exist, separate from `assistant` (which remains the
assist-button role): `skills_provider` and `skills_client`. A plugin requests
them through dedicated metadata keys rather than `.CAPABILITIES`, because
hubs that predate skills reject unknown capability names and would refuse the
whole plugin:

- `com.anezium.rokidbus.plugin.SKILLS` with `android:resource` pointing at a raw
  JSON catalog requests `skills_provider`;
- `com.anezium.rokidbus.plugin.SKILLS_CLIENT` with value `true` requests
  `skills_client`.

A current hub adds the requested grant to the descriptor's requested set, so
declaring either key follows the existing reapproval rule: the plugin returns
to Pending until the user approves it again. Listing `skills_provider` or
`skills_client` in `.CAPABILITIES` is accepted by current hubs but makes the
plugin invalid on older ones. A malformed skills declaration never invalidates
the plugin; it disables skill exposure and shows a diagnostic.

On top of both grants, the user approves each caller/provider/operation
triple separately, on the provider's Plugin access screen. The approval is
bound to both principals (package, plugin id, signing digest), the operation
id, its major contract version, and the operation's digest. A changed
operation contract, a new operation, or a new signing key starts disabled.
Installing or approving a plugin's ordinary HUD capabilities never enables a
skill.

### Catalog

The hub reads the catalog during ordinary discovery, from the provider's APK
resources, without starting the plugin. Limits: 64 KiB UTF-8 per catalog, 32
operations, 2 KiB UTF-8 per description, 64-character labels, three examples
of at most 160 characters.

```json
{
  "version": 1,
  "operations": [{
    "id": "get_departures",
    "version": 1,
    "label": "Departures at a stop",
    "description": "Live departures at a stop returned by an earlier result.",
    "examples": ["When is the next tram?"],
    "effect": "read",
    "cancellable": true,
    "deduplicates": true,
    "requires": [],
    "prerequisites": ["network"],
    "data": ["place_names", "schedules"],
    "input": {"type": "object", "properties": {"stop": {"type": "string", "nexusRef": "stop"}}, "required": ["stop"]},
    "output": {"type": "object", "properties": {}}
  }]
}
```

- `id` matches `[a-z][a-z0-9_]{1,47}`; `version` is the major contract version,
  1 to 999. The hub supplies the provider identity.
- `effect` is `read` or `action`. `cancellable` and `deduplicates` declare
  whether the provider honours cancellation and duplicate suppression.
- `requires` lists Nexus grants the operation needs from the provider's
  ordinary grant; v1 accepts only `surfaces`.
- `prerequisites` are plugin-owned Android access: `network`, `location`,
  `notification_access`.
- `data` names what a result may return, from `place_names`, `schedules`,
  `itinerary`, `media_metadata`, `playback_state`, `status`, `text`. At least
  one is required.
- Unknown keys, values, or schema keywords invalidate the whole catalog.

`input` and `output` use a JSON Schema subset. Each node has one `type`:
`object` (`properties`, `required`, `additionalProperties` absent or `false`;
unknown properties are always rejected), `string` (`maxLength` required up to
4096, optional `minLength`, or `enum` of at most 32 values), `integer` and
`number` (`minimum` and `maximum` required), `boolean`, or `array` (`items`,
`maxItems` required up to 64, optional `minItems`). `description` is allowed
on any node (300 characters). Depth is at most 6, nodes at most 128, and
properties per object at most 24. There are no references, combinators,
patterns, formats, or nulls. Both roots are objects.

`nexusRef` is the one extension: a string property whose value is an entity
reference of the named type (`[a-z][a-z0-9_]{1,31}`). In a result, the
provider writes its own identifier there (at most 512 characters) and the hub
replaces it with an opaque handle, `r_` followed by 22 URL-safe characters. In
arguments, the caller must pass a handle that the hub issued to the same
caller session, for the same provider, catalog revision, and entity type; the
hub swaps it back for the provider's identifier before dispatch, and the
provider validates that identifier again. A handle is not authorization and
not proof of freshness. Handles expire after ten idle minutes, at most 256
per session, and are discarded on session close, revocation, package change,
and hub restart.

### Paths

| Path | Direction | Gate |
|---|---|---|
| `/skills/catalog/request` | caller to hub | `skills_client` |
| `/skills/catalog/reply` | hub to caller | hub-only direct reply |
| `/skills/invoke` | caller to hub | `skills_client` |
| `/skills/cancel` | caller to hub | `skills_client` |
| `/skills/session/close` | caller to hub | `skills_client` |
| `/skills/result` | hub to caller | hub-only direct reply |
| `/skills/provider/invoke` | hub to provider | hub-only direct delivery |
| `/skills/provider/cancel` | hub to provider | hub-only direct delivery |
| `/skills/provider/result` | provider to hub | `skills_provider` |

`/skills` is a reserved root. Deliveries are owner-scoped, need no receive
prefix, and carry the hub-stamped `pluginId` of their recipient. Every payload
has `version: 1`; any other version, missing field, or unknown value fails
closed.

A phone hub that routes skills adds `skillsVersion: 1` to the
`/system/plugin/registration` metadata. The SDK gates its skills helpers on it.

### Catalog lookup

`/skills/catalog/request` is `{"version":1}`. The reply, on the same envelope
id, lists only operations approved for the authenticated caller, at most 32:

```json
{"version":1,"pluginId":"assistant","operations":[{
  "alias":"sk_transit__get_departures","providerId":"transit","providerName":"Transit",
  "operation":"get_departures","version":1,"label":"Departures at a stop",
  "description":"Live departures at a stop returned by an earlier result.","examples":[],
  "effect":"read","cancellable":true,"availability":"ready","input":{"type":"object"},"data":["schedules"]}]}
```

`alias` is the model-facing tool name, generated from the authenticated
provider and operation ids with the reserved `sk_` prefix; no built-in tool
may use it. `availability` is `ready`, `setup_required` (the provider lacks a
grant listed in `requires`), or `temporarily_unavailable`; the phone UI also
shows `absent`, `disabled`, and `incompatible`. Descriptions are the
provider's untrusted text: they never grant, approve, or route anything.

### Invocation

```json
{"version":1,"session":"conv-2f9c1a0b","requestKey":"turn-3:call_1",
 "alias":"sk_transit__get_departures","arguments":{"stop":"r_AbCdEfGhIjKlMnOpQrStUv"}}
```

`session` is the caller's conversation session (8 to 64 of
`[A-Za-z0-9_-]`); `requestKey` identifies this request within it for duplicate
handling. The hub assigns the invocation id. Before dispatch the hub checks,
in order: the caller's live registration and `skills_client` grant; the alias;
the provider's grant, `skills_provider`, and any `requires`; the operation
approval and digest; argument size (16 KiB) and schema; every handle; the
duplicate ledger; and the limits. A rejection is an ordinary `/skills/result`
with status `failed` and dispatch `none`.

- One invocation may execute per caller session and at most four globally.
  Excess work fails with `busy`; nothing is queued.
- The deadline is 15 seconds from acceptance, cold start included.
- An exact duplicate (`session`, `requestKey`, same arguments) reuses the
  running or cached outcome. The same key with different arguments fails with
  `operation_conflict`. The ledger keeps 128 entries per session. This is not
  durable exactly-once execution; uncertain actions are never replayed.

If the provider is not registered, the hub binds it through a dedicated
invocation lease, waits up to five seconds for registration inside the
deadline, and delivers without `/system/plugin/open`. The lease is separate
from the foreground slot and the audio background slot: finishing a call
never closes an open provider, interrupts its audio, or resets its surface,
and closing the provider's surface never strands a live call. The binding is
released when no invocation needs it. While a provider is bound only by a
lease, the hub refuses its surface, Ink, notice, pin, microphone, speech, TTS,
and camera traffic, and it cannot be adopted as foreground. It may start or
update an activity only while running an operation that lists `surfaces` in
`requires`; the launcher bundle's owner-stamped `/activity/result`,
`/activity/geometry`, and `/activity/heading` follow the same activity rule,
and `/notice/withdraw` is notice traffic. Page answers (`/page/*`) are refused
too, unless the wearer asked the glasses for one of the provider's pages: the
page broker's own binding for that request counts as a display session. The
refusal is the bus error `SKILL_LEASE_DENIED`, checked for every
plugin-originated path, the page route included. A bind refusal is
`unavailable`.

Hub to provider, `/skills/provider/invoke`:

```json
{"version":1,"pluginId":"transit","invocationId":"inv_7c2d9e41a0",
 "operation":"get_departures","contractVersion":1,
 "arguments":{"stop":"<provider identifier>"},"deadlineMs":14200}
```

`deadlineMs` is the time left. Provider to hub, `/skills/provider/result`,
exactly once:

```json
{"version":1,"invocationId":"inv_7c2d9e41a0","status":"completed",
 "observedAt":1790000000000,"data":{}}
```

The hub accepts it only from the registration of the exact provider principal
it dispatched to, only for a live invocation id, and only within 16 KiB. Data
must validate against the declared output schema; otherwise the caller
receives `failed` with `invalid_result` for a read, or `unknown` for an
action. Grants, approval, and the caller session are rechecked immediately
before release.

### Results

`/skills/result` goes only to the caller's registration:

```json
{"version":1,"pluginId":"assistant","session":"conv-2f9c1a0b","requestKey":"turn-3:call_1",
 "invocationId":"inv_7c2d9e41a0","providerId":"transit","operation":"get_departures",
 "alias":"sk_transit__get_departures","contractVersion":1,"status":"completed",
 "observedAt":1790000000000,"data":{}}
```

| Status | Meaning |
|---|---|
| `completed` | The read finished or the postcondition was observed; `data` is present. An empty read is valid. |
| `accepted` | Dispatch known, completion not observed. Terminal in v1. |
| `needs_input` | No effect; `input` carries `reason`, optional `prompt`, and at most eight `choices` of `{label, detail?, ref}` where `ref` is a hub handle. |
| `failed` | `error` carries `code` and `dispatch` (`none`, `dispatched`, `unknown`). |
| `unknown` | Execution or completion cannot be established. Never success, never proof of no effect. |

Hub error codes: `permission_required`, `setup_required`,
`unsupported_operation`, `invalid_arguments`, `busy`, `unavailable`,
`stale_reference`, `deadline_exceeded`, `cancelled`, `operation_conflict`,
`invalid_result`. Providers may add domain codes matching
`[a-z][a-z0-9_]{1,47}`.

### Cancellation, sessions, and revocation

`/skills/cancel` is `{"version":1,"session":"…","requestKey":"…"}`. The hub
forwards `/skills/provider/cancel`
`{"version":1,"pluginId":"…","invocationId":"…","reason":"…"}` when the call was
dispatched and answers the caller with `failed`/`cancelled` and the known
dispatch state. Cancellation stops remaining work where possible and never
claims to reverse an effect.

`/skills/session/close` `{"version":1,"session":"…"}` cancels that session's
invocations and drops its handles and ledger. Sessions also close after 30
idle minutes, and a caller keeps at most four.

Deadline expiry, caller disconnect, provider binder death, revocation of
either side, package replacement, and hub restart all end the invocation and
release its lease. The caller receives `failed` with `deadline_exceeded`,
`cancelled`, or `unavailable`, and dispatch `unknown` once the call was
delivered. Late provider results are fenced by invocation id and dropped.

The hub journal records operation id, provider id, duration, status or error
code, and dispatch state. It never records arguments, results, handles,
prompts, or provider identifiers.

## Hub capabilities announcements

Both hubs announce an additive JSON payload on `/system/hub/capabilities`;
unknown fields are ignorable in both directions, so fields only ever get added.

- Glasses → phone (`GlassesHubCapabilitiesContract`): `version`, renderer
  `features` bits, `imageSurfaceVersion`, `pinSurfaceVersion`,
  `noticeSurfaceVersion`, `activitySurfaceVersion`, `inkSurfaceVersion`,
  `editableSurfaceVersion`, `activityExtrasVersion`, `ttsVersion`,
  `pageSessionVersion`, `launcherInteractiveVersion` (see "Launcher bundle v1"),
  `maxImageBytes`, the glasses app
  `versionName` (drives the phone-side glasses update checker), and
  `setupComplete` (self-arm onboarding state; the phone preserves the last
  known value across link loss — only a live announcement can lower it), with
  the rest of the setup progress fields.
- Phone → glasses (`PhoneHubCapabilitiesContract`): `version`, `features` bits
  (including `CAMERA_CONSUMER_READY`), and `cameraConsumerName` — the display
  name the glasses launcher uses for the synthesized camera entry (present
  only while a consumer is ready, ≤ 80 chars). The additive
  `activityAlwaysExpanded` boolean carries the wearer's platform setting; it
  defaults to `false` when absent and is never plugin-controlled. Also
  `hudTopInsetDp` (0..120) and `hudPositionAuto`, the wearer's HUD position
  settings; `pageTextSize` (`normal`, `large` or `xlarge`; absent or unknown reads as
  `normal`), the wearer's launcher page text size; `pageSessionVersion`;
  `launcherInteractiveVersion`; and, only when
  the user chose one on the phone, `launcherBackend` (`session` or `legacy`).
  The glasses rebuild these capabilities field by field, so a new phone field
  must be carried through there too.

## Transport selection (hub-side routing)

1. Destination local (a client on the same side registered the path) → deliver directly;
   binary delivery is capped at 512 KiB.
2. Remote binary envelope → SPP only; if SPP is down, reply `/error`
   `{code:"NO_DATA_PLANE", forId:<id>}` to the sender.
3. Remote JSON envelope ≤ 3 KB → CXR control plane if link up, else SPP.
4. Remote JSON envelope > 3 KB → SPP only; if SPP down, reply `/error`
   `{code:"NO_DATA_PLANE", forId:<id>}` to the sender.
5. Nothing up → `/error` `{code:"NO_LINK", forId:<id>}`.

An `/error` the phone hands to a plugin carries `pluginId` like every other
plugin-bound envelope. Hubs before 1.4.6 omitted it, and the SDK's per-plugin
filter dropped every such error before the plugin's code saw it.

## AIDL contract (in `:bus-client`, package `com.anezium.rokidbus.client`)

```aidl
// IBusCallback.aidl
oneway interface IBusCallback {
    void onMessage(String path, String id, in byte[] payload); // payload = JSON bytes
    void onLinkState(int state); // bitmask below
    void onBinaryMessage(String path, String id, in byte[] meta, in byte[] data);
    void onGlassesAiButton(boolean active);
}

// IBusService.aidl
interface IBusService {
    int apiVersion();                       // returns 3
    void register(String clientId, in String[] pathPrefixes, IBusCallback cb);
    void unregister(in IBusCallback cb);
    oneway void send(String path, String id, in byte[] payload);
    int linkState();
    oneway void sendBinary(String path, String id, in byte[] meta, in byte[] data);
    int registerPlugin(String packageName, String pluginId, IBusCallback cb);
    int capabilities();
    String approvedCapabilities(String pluginId);   // the caller's own grants
}
```

`approvedCapabilities` answers the caller's own grants as a comma-separated
list, and only ever the caller's: it is resolved from the registration the
calling UID already holds, so an unknown plugin id, another app's id, or a
caller with no live registration all get `""` rather than somebody else's
grants. It exists because `registerPlugin` answers APPROVED synchronously while
the grant list follows behind it as a `/plugin/registration` message — measured
on hardware at 16 ms apart — so a plugin acting the instant it is approved read
an empty grant set and was refused a capability the wearer had approved. A hub
too old to answer fails this one call, the SDK reads null, and the message path
stays in charge exactly as before.

The method order is append-only so transaction codes remain stable. Link-state
bits are `1 = CXR_CONTROL_UP`, `2 = SPP_DATA_UP`, and
`4 = GLASSES_BT_BONDED_OR_PHONE_CONNECTED`, and `8 = GLASSES_WORN`.

Hub feature bits share one value space regardless of direction. Bit `2` is
`IMAGE_SURFACE`, bit `4` is `CAMERA_CONSUMER_READY`, bit `8` is
`CAMERA_FROZEN_SPP`, bit `16` is `CAMERA_LOHS_REVERSE_REQUIRED` (sent only in
phone-to-glasses camera announcements), bit `32` is `PIN_SURFACE`, bit `64` is
`NOTICE_SURFACE`, bit `128` is `ACTIVITY_SURFACE`, bit `256` is
`PHONE_ASSISTED_SETUP`, bit `512` is `TTS`, bit `1024` is `INK_SURFACE`,
bit `2048` is `EDITABLE_SURFACE`, and bit `4096` is `ACTIVITY_EXTRAS`.
Bit `262144` (`1 << 18`) is `GLASSES_AUDIO_RELAY`, announced only by glasses.
It enables the dedicated authenticated audio socket described below, never a plugin route.
The phone does not
include renderer bits in camera announcements. The glasses hub announces its
renderer after either remote link connects by sending
`/system/hub/capabilities` with
`{"version":1,"features":7906,"imageSurfaceVersion":1,"pinSurfaceVersion":1,"noticeSurfaceVersion":5,"activitySurfaceVersion":1,"inkSurfaceVersion":1,"editableSurfaceVersion":1,"activityExtrasVersion":1,"ttsVersion":1,"maxImageBytes":65536,"versionName":"1.0.0","setupComplete":true}`
when every current renderer feature, including runtime TTS, is available. The
`features` value is the bitwise sum; TTS may be absent at runtime.
`versionName` is the optional glasses app `BuildConfig.VERSION_NAME`; older glasses
omit it and newer phones treat the missing field as an unknown installed version.
`setupComplete` reports whether the on-device self-arm onboarding state is `COMPLETE`;
older payloads omit it and newer phones default the missing field to `false`. A glasses
hub linked during the transition re-announces capabilities so the phone sees it live.
The phone hub exposes renderer features to local plugins only after receiving
their valid versioned announcements. `IMAGE_SURFACE` additionally requires
`SPP_DATA_UP` and is cleared when all glasses links drop. `PIN_SURFACE` is not:
it survives link drops, because a pin has canonical phone-side state and an
announce-time resend, so one pushed while the glasses are asleep is held and
delivered on reconnect rather than refused. Activities likewise have canonical
phone-side state and reconnect resends, but owner disconnect still ends them;
notices remain live moments and are never held for a down link. A later
announcement overwrites the remembered feature value. Capability changes are surfaced by
another link-state callback so clients refresh `capabilities()`; callers must not
cache a one-time Binder result. Old glasses hubs do not announce the bit, so the
plugin API version remains 3 and typed image, pin, notice, activity, and Ink
calls fail locally with `CAPABILITY_NOT_AVAILABLE`. Image surfaces, pins,
notices, and activities remain covered by the existing `surfaces` user grant;
their feature bits are not plugin descriptor capabilities. Ink requires both
the `INK_SURFACE` bit with `inkSurfaceVersion == 1` and the separate
`ink_surface` plugin grant.

Request/response is NOT in AIDL: the `BusClient` wrapper implements it — a request is
`send(path, id, payload)` + a pending map keyed by `id`; any reply is delivered by the
responder to path `<request-path>/reply` carrying the same `id`. Timeout default 15 s.

## Client wrapper API (Kotlin, `:bus-client`)

```kotlin
class BusClient(context, clientId, pathPrefixes: List<String>, listener: (BusEvent) -> Unit)
    fun connect()                     // binds the local hub (action, see below), auto-reconnects
    fun send(path, payload: JSONObject)
    fun sendBinary(path, meta: JSONObject, data: ByteArray)
    fun request(path, payload, timeoutMs = 15_000): JSONObject   // suspend + callback overloads
    fun linkState(): Int
    fun capabilities(): Int
    fun approvedCapabilities(): String?   // null when the hub predates the call
    fun close()
```

The typed plugin wrapper adds pin and activity methods directly to
`NexusPluginClient`, because both are independent from any
`NexusSurfaceSession`:

```kotlin
fun showPin(pin: NexusPin): NexusSdkResult
fun hidePin(): NexusSdkResult
val supportsPinSurface: Boolean

fun startActivity(activity: NexusActivity): NexusSdkResult
fun updateActivity(
    activity: NexusActivity,
    significant: Boolean = false,
    urgent: Boolean = false,
): NexusSdkResult
fun endActivity(): NexusSdkResult
val supportsActivitySurface: Boolean

// Launcher bundle.
fun supportsLauncherInteractive(): Boolean
fun sendActivityCommandResult(command: NexusActivityCommand, result: NexusActivityCommandResult): NexusSdkResult
fun publishActivityGeometry(revision: Long, geometry: RouteGeometry): NexusSdkResult
fun publishActivityHeading(deg: Double, accuracyDeg: Double? = null): NexusSdkResult
fun withdrawNotice(eventKey: String): NexusSdkResult
```

`NexusPluginCallbacks` receives `onActivityAction(id: String)`,
`onActivityCommand(command: NexusActivityCommand): NexusActivityCommandResult?`
(launcher bundle; its default calls `onActivityAction` and returns null, which
sends no result) and `onActivityClosed(reason: String)`. `NexusPluginService`
exposes them as `onNexusActivityAction(id: String)`,
`onNexusActivityCommand(command)` and `onNexusActivityClosed(reason: String)`.

The typed Ink wrapper is session-scoped because the phone retains compiled
state between data patches:

```kotlin
fun NexusPluginClient.inkSurfaceSession(localSurfaceId: String): NexusInkSurfaceSession

class NexusInkSurfaceSession {
    fun show(page: String, data: JSONObject? = null, handlesBack: Boolean = false): NexusSdkResult
    fun update(data: JSONObject): NexusSdkResult
    fun hide(): NexusSdkResult
}

val NexusPluginClient.supportsInkSurface: Boolean
```

`NexusPluginCallbacks` receives `onInkReady`, `onInkAction`, `onInkClosed`, and
`onInkError`; `NexusPluginService` exposes the corresponding
`onNexusInk*` overrides and `nexusInkSurfaceSession(localSurfaceId)` factory.
Local size failures and remote compiler/renderer failures use the same typed
`NexusInkProblem` callback path.

The hub service is discovered by **intent action** `com.anezium.rokidbus.action.HUB`
(each hub app exports a `BusHubService` with that action; the lib resolves it via
PackageManager — same binary works on phone and glasses).

## Wake-on-message (glasses supervisor; symmetric code, phone rarely needs it)

Client apps that must be wakeable declare in their manifest:

```xml
<service android:name="com.anezium.rokidbus.client.BusClientService"
    android:exported="true">
    <intent-filter>
        <action android:name="com.anezium.rokidbus.action.CLIENT" />
    </intent-filter>
    <meta-data android:name="com.anezium.rokidbus.paths" android:value="/probe" />
</service>
```

`BusClientService` lives in `:bus-client`: on bind it calls an app-supplied factory
(abstract method or registered singleton) so the app process boots its `BusClient`.

Hub flow for a message whose path has no live registration:
`queryIntentServices(action CLIENT)` → match `meta-data` path prefix →
`bindService(BIND_AUTO_CREATE)` → wait for the client's `register()` (max 5 s) →
flush queue (per-path queue, cap 32 msgs / 512 KB, TTL 30 s) → keep the bind while
traffic flows, unbind after 60 s idle (that's the reaper).

Hub manifests use `<queries><intent><action android:name="com.anezium.rokidbus.action.CLIENT"/></intent></queries>`.

## Phone hub specifics

- Foreground service (connectedDevice type, exists). Owns: CXRLink (auth token flow
  copied from Relay's `CxrLAuth` — a small activity with "Authorize with Hi Rokid"
  button storing the token in prefs), SPP client with reconnect/backoff (exists),
  AIDL `BusHubService`, HTTP proxy.
- HTTP proxy service listens on bus path `/http/request`
  `{url, method?, headers?, body?}`. Every `/http/request/reply` chunk, terminal
  marker, and error is a binary frame with raw response bytes in `data` (empty
  for terminal/error frames) and JSON metadata
  `{status, bytes, done, totalBytes?, error?}`. Remote replies retain the request
  `id` and stay on SPP, preserving FIFO order; local callers receive the same
  binary shape over Binder. The allowlist currently contains `api.transitous.org`.
- CXR link state changes broadcast to all registered clients via `onLinkState`;
  AI-assist start/stop edges broadcast via `onGlassesAiButton` with no capability
  gate and no assistant side effect.
- The assistant takeover switch (`AssistantTakeoverStore`, on by default) is
  read on every assist-button press ahead of the grant lookup; paused, the press
  stays with Rokid's assistant. Plugins move it over the bus (see *Assistant
  takeover v1*); the phone shows the same switch under the `assistant` grant on
  the plugin's permissions screen.

## Glasses hub specifics

- AccessibilityService anchor + BootReceiver (exists). Owns: SPP server (exists),
  CXR-S subscription (key `rokidbus`), AIDL `BusHubService`, supervisor above.
- `/hub/probe` is an internal diagnostic envelope sent by the glasses CXR bridge
  after connection and consumed by the phone hub.
- `ProbeBroadcastReceiver` remains a debug entry point for component-targeted broadcasts.

## Trusted core phone controls v1

Native-app discovery, remote text input, and system navigation are hub-owned
features, as are the launcher bundle's composer capture (`/core/compose/*`),
ambient preferences (`/core/ambient/*`), quick-action policy
(`/core/policy/quick-actions`) and history purge (`/core/notice/purge`),
described in "Launcher bundle v1". Every path begins `/core/`, is reserved by
`PathRules`, and is consumed before plugin routing. No plugin capability authorizes sending or
subscribing to these paths, and no external registration can impersonate either
hub. All payloads are versioned JSON; binary bodies are invalid, except the file
chunks on `/core/files/data` described under *Glasses files*.

### Native apps

- Phone → glasses `/core/native-apps/request`: a `list_request`, or a
  `launch_request` naming one package.
- Glasses → phone `/core/native-apps/result`: matching `list_result` or
  `launch_result`. The response preserves the bus-envelope id; the phone accepts
  state changes only for a still-pending contract `requestId`.

The glasses enumerate `ACTION_MAIN` + `CATEGORY_LAUNCHER` activities, exclude
the glasses hub itself, deduplicate by package, sort by label/package, and cap
the result at 64 entries. Labels are trimmed/control-stripped and limited to 96
characters; packages are validated before launch. If a full result does not fit
the current transport, the glasses send the largest valid prefix that does.
This protocol lists and opens apps that are already installed. It has no APK
download, transfer, install, uninstall, or privilege-elevation operation.
Launching one of the setup packages below (MicroG, YouTube, Reddit) also turns
the glasses' Wi-Fi on when it is off and hands the radio to the wearer, so
Nexus does not switch it off again; other apps launch without touching Wi-Fi.

YouTube setup also uses these same trusted routes for `youtube_setup_request`
and `youtube_setup_result` (version 1, matching `requestId`). The request has no
package selector. The result contains `sdk` and exactly three `apps`, in order:
`app.revanced.android.gms`, `app.morphe.android.youtube`, and
`app.morphe.android.youtube.rokidtest`. Each entry contains `packageName`, integer
`versionCode` (zero means absent), `signer` (a lowercase SHA-256 certificate digest,
or empty when absent/unverifiable), and boolean `launchable`. Missing or ambiguous
signers never authorize an update. This bounded inventory includes installed apps
without launcher icons and fits in 2,000 UTF-8 bytes. It contains no account state.
Older hubs do not support this request; the phone times out with an update prompt.

Reddit setup (1.7.0) uses the same shape as `reddit_setup_request` and
`reddit_setup_result`, with exactly one app, `com.reddit.frontpage`, under the
same entry rules.

The phone's private YouTube and Reddit setup screens download or import and verify
APKs locally, then use the existing CXR upload/install API. Installation adds no bus
route or plugin capability. The phone hub may receive a patched APK from the Patcher
plugin with the explicit `youtube` or `reddit` target id as an Android activity-result
content URI;
it copies and validates the bytes
through the same private import path, without trusting result metadata. A fresh inventory is required before upload and after the SDK
reports success; Nexus never uninstalls an app to resolve a signature conflict.

### Remote input

- Glasses → phone `/core/remote-input/session`: `session_open` and
  `session_closed` from the Nexus IME.
- Phone → glasses `/core/remote-input/command`: `commit_text`,
  `set_composing_text`, `finish_composing_text`, `delete_surrounding_text`,
  `perform_editor_action`, or `close`.
- Glasses → phone `/core/remote-input/status`: readiness, cumulative applied
  sequence, rejection with expected sequence, or closure.

Only the editor-owned active session accepts commands. Session ids are random,
commands carry a monotonically increasing safe-integer sequence, duplicates are
acknowledged without applying twice, and out-of-order commands are rejected with
the next expected sequence. A text-bearing delta is at most 256 UTF-16 code
units and 512 UTF-8 bytes; messages are at most the 3 KiB CXR-control budget.

The protocol deliberately carries editing deltas, never an editor snapshot.
The glasses send input type, IME options, target package, and a derived
`sensitive` flag, but never the field's current text, selection, surrounding
text, password, or extracted document. The phone keeps typed/composing text
ephemeral, redacts text-bearing model strings, sets `FLAG_SECURE` for sensitive
sessions, and clears state on close or transport loss. Implementations must not
persist or log command JSON.

`session_open` may carry `"keyboardRequested": true`, and only when the focused
field is the glasses hub's own editable-surface field: a plugin asked for text,
rather than the wearer landing on a field while moving through a screen. The
glasses trust the marker only from their own package. The phone may then bring
its keyboard screen forward without being asked. The phone also offers a local,
default-off YouTube auto-keyboard preference: when enabled, sessions targeting
exactly `app.morphe.android.youtube` or `app.morphe.android.youtube.rokidtest`
receive the same phone UI behavior. This does not change the wire flag or trust
foreign editor markers; other sessions wait for the user to open the keyboard.
Absent means `false`; a present non-boolean value
makes the message invalid. Older phones ignore the field.

### Remote navigation

- Phone → glasses `/core/navigation/request`: one of `previous`, `next`,
  `select`, or `back`, with a unique request id.
- Glasses → phone `/core/navigation/result`: the same id/action with success or
  `service_unavailable`, `action_unavailable`, `invalid_request`, or `internal`.

The glasses AccessibilityService moves accessibility/input focus through the
current readable window, clicks the focused node or a clickable ancestor, and
uses Android's global BACK action. It does not inject shell or ADB commands.
Results are kept in a bounded replay cache, so a transport retry with the same
request id returns the prior result instead of performing the action twice.

### Remote pointer

- Phone → glasses `/core/pointer/command`: `show`, `move`, `move_end`,
  `click`, `long_press`, or `hide`.
- Glasses → phone `/core/pointer/result`: the same stream id, sequence, and
  action with success or `service_unavailable`, `action_unavailable`,
  `gesture_cancelled`, `stale_sequence`, `stream_retired`,
  `stream_not_started`, or `internal`.

The phone-side API accepts relative normalized trackpad deltas and coalesces
movement to at most one update every 34 ms (29.4 updates/s). With CXR-L up, the
phone hub normally translates those updates to the ROM's `Tools` custom-command
protocol: `enterTouch`, relative `moving` deltas in the nominal 480×640 display,
`move_end`, `click`, `long_press`, and `exitTouch`. Rokid's system assistserver
draws its cursor and injects the resulting touchscreen events. This direct path
does not enter the Nexus bus.

The versioned hub-to-hub contract above is the fallback when the vendor command
cannot be submitted. It carries the phone hub's absolute normalized position so
a duplicate or delayed move is idempotent. Every action except `hide` carries
`x` and `y` numbers in `[0,1]`. A click or long press always carries its own
position, so it cannot land at an older cursor location if CXR and SPP delivery
cross during a transport change.

Every command carries a random `streamId` and a monotonically increasing
safe-integer `sequence`. A stream begins with `show`. The glasses reserve a
sequence before performing its effect, cache completed results, reject stale
sequences, and retire the old stream when a new one begins. A replay therefore
cannot move twice or synthesize a second tap, including while the original tap
gesture is still in flight.

For fallback commands the glasses draw the cursor in a non-focusable,
non-touchable `TYPE_ACCESSIBILITY_OVERLAY` owned by the already-enabled Nexus
accessibility service. `click` and `long_press` use
`AccessibilityService.dispatchGesture` at the displayed cursor centre. Link
loss and inactivity hide the overlay. Neither pointer path runs a shell command,
writes a setting, or requests an additional permission. The fallback is a
trusted hub-to-hub control under `/core`; it has no plugin capability, receive
prefix, or public SDK surface.

### Glasses files

The phone hub's *Glasses files* screen browses the glasses' shared storage and
moves files both ways. The glasses hub announces it with capability bit
`GLASSES_FILES` (`1 << 13`); a phone that does not see the bit asks for a
glasses update instead of sending.

- Phone → glasses `/core/files/request`: `list`, `mkdir`, `delete`,
  `grant_access`, `upload_begin`, `upload_end`, `download_begin`,
  `download_progress`, or `cancel`.
- Glasses → phone `/core/files/result`: `list_result`, `operation_result`,
  `upload_ready`, `upload_progress`, `upload_done`, `download_ready`,
  `download_end`, or `transfer_failed`.
- Either direction `/core/files/data`: one binary chunk (at most 64 KiB, 32 KiB
  in practice) whose JSON meta carries the `transferId` and absolute `offset`.

Every message carries `version: 1` and a `type`. Requests carry a `requestId`,
transfers a `transferId`; both match `[A-Za-z0-9][A-Za-z0-9_-]{7,127}`.

Paths are relative to the glasses' shared-storage root (`/storage/emulated/0`),
`/`-separated, with the root as the empty string. A path is at most 1,024
characters and 32 segments; a segment is 1-255 UTF-8 bytes, never `.` or `..`,
and contains no `/`, `\`, control character or lone surrogate. Neither hub sends
or accepts an absolute path, and the glasses re-check every resolution against
their canonical root. `Android/data` and `Android/obb` (any case) are refused as
`protected` before Android is asked.

`list_result` returns up to 200 entries (`name`, `dir`, `size`, `mtime`) from
`offset`, folders first and then names case-insensitively, plus `total` and the
glasses' `access`: `full` when the hub holds all-files access, `limited` when only
scoped storage applies (other apps' non-media files hidden, writes limited to
`Download` and `Documents`). A full page fits the 128 KiB message budget; without
the data plane the glasses send the largest prefix that fits a control message.
`mkdir` creates one folder, `delete` removes one file or one empty folder, never
recursively. `delete` carries `dir`, the type the user confirmed; the glasses
answer `changed` and delete nothing when the entry at that path is no longer of
that type. They first move the entry to a private random name, check what they
moved, and put it back unless it is still the confirmed type. Only the hubs originate this subtree: both refuse every local Binder
send under `/core/files`, debug builds included, and never deliver it to local
subscribers. `grant_access` makes the glasses grant themselves all-files access
through their fixed ADB command (`appops set <glasses package>
MANAGE_EXTERNAL_STORAGE allow`); when that is unavailable they open Android's
own switch for the wearer and answer `needsWearer: true`. Self-arm grants the same
appop best effort.

Transfers use the photo-sync discipline: the receiver acknowledges what it has
durably written, the sender stays within a 128 KiB window, and the terminator is
sent only after every byte is acknowledged, because control JSON and binary
chunks ride different transports. A chunk at any offset other than the next
expected byte fails the transfer.

- Upload: `upload_begin` names the folder, file name and size. If a file with that
  name and size is already there the glasses answer `upload_done` with
  `alreadyPresent: true`. Otherwise they check free space for twice the file plus 64 MiB spare
  (publication briefly holds the staging copy and the final file; unknown free
  space counts as none, and room for one copy is checked again before publishing),
  choose the final name (`book (1).pdf` on a collision, never an overwrite), open
  a hidden `.nexus-<id>.nexuspart` staging file in the same folder and answer
  `upload_ready`. Chunks follow; `upload_progress` acks every two chunks and at
  the end. `upload_end` carries the SHA-256; the glasses verify it, copy the verified
  bytes into a file created exclusively (`O_EXCL`) under the final name, taking
  the next numbered name if it was taken meanwhile, and answer `upload_done`.
  Shared storage is FUSE, with no `link()` and no no-replace rename, so nothing
  is ever renamed onto a destination. Staging files
  untouched for ten minutes are deleted when their folder is listed.
- Download: `download_begin` names a file; the glasses answer `download_ready`
  with size and mtime, stream chunks, and send `download_end` with the SHA-256
  after the phone's `download_progress` covers the whole file. The phone writes
  into `Download/Nexus/` through MediaStore with `IS_PENDING` until the digest
  matches.

One transfer runs at a time; a new begin supersedes a stale one. A transfer idle
for 30 s, a `cancel`, or loss of the data plane ends it on both sides and removes
partial files. A new attempt starts from zero; an active Wi-Fi lane can fall back
to the bus as described below.

#### Wi-Fi lane

When the phone is on a Wi-Fi network and the glasses advertise capability bit
`GLASSES_FILES_LANE` (`1 << 14`), `upload_begin` and `download_begin` carry
`lane: true`. If the glasses also have a Wi-Fi IPv4 address, `upload_ready` /
`download_ready` carry `lane: {host, port, key}`: a literal IPv4 address, a
port, and a fresh 256-bit key (base64). Absent fields mean no lane; a malformed
`lane` invalidates the message. Older hubs ignore both sides.

The glasses listen on that address only, for at most 8 s, and hold a
high-performance Wi-Fi lock for the transfer. The phone connects from its Wi-Fi
network (never mobile data), within 3 s, and its first frame is a hello: magic
`NXFL`, version 1, the transfer id, and
`HMAC-SHA256(key, "nexus-files-lane-hello:" + transferId)`. Each connection gets
1 s to send a good hello; a wrong, silent or slow one is closed and the glasses
keep listening (backlog 4), so another device on the network can delay the phone
but not take its place. The port closes as soon as the phone is in. The glasses
answer the hello with a sealed ack of 0 bytes, and the phone counts the lane as
open only once that answer arrives (it waits 9 s, longer than the glasses' whole
budget): a TCP connection alone may reach an unrelated device on another
network. Every later frame in either direction is
`[type u8][length u32][AES-256-GCM ciphertext]`, type 1 = data
(`offset u64` + bytes) and type 2 = ack (`staged u64`); the nonce is a direction
byte (`P` phone to glasses, `G` glasses to phone), three zero bytes and a
per-direction 64-bit frame counter, and the AAD is
`"nexus-files-lane:" + transferId + ":" + type`, so frames cannot be replayed,
reordered or reflected.

Over a lane, chunks are 256 KiB, the window is 4 MiB, and acks travel back over
the lane; control (`*_begin`, `*_ready`, `upload_end`, `download_end`, `cancel`,
failures) stays on the bus, and the SHA-256 terminator still follows a full
ack. A lane that cannot be opened leaves the transfer on Bluetooth; the phone then
sends `lane_declined` `{transferId}`, which ends the glasses' wait at once (a
download would otherwise hold its first byte until the 8 s budget runs out).

If an opened lane breaks before every byte is acknowledged while the bus is
still up, either hub sends `lane_resync` `{transferId}` over its existing
request/result route. Both hubs close the lane and ignore any later lane frame,
including frames already queued for writing. This switch happens at most once
per transfer; it never opens another lane. The receiver freezes its next offset
after the last completed staging write and sends `bus_resume`
`{transferId, staged}` over the bus: a result for uploads, a request for downloads.
The sender echoes that exact `bus_resume` offset on the opposite route to confirm
it, rewinds its source to that offset, and continues using the normal bus chunk
and window sizes. The receiver may accept bus chunks after sending its offset,
since binary chunks can overtake the JSON confirmation. Bus chunk metadata carries
`busEpoch`: omitted or integer `0` for the original stream, integer `1` for the
irreversible resumed stream. Senders capture the epoch before submitting bytes,
including across send retries. Epoch 1 is captured only after the receiver snapshot
is installed and the sending worker has processed its source rewind. After freezing
the snapshot, receivers ignore epoch-0 chunks even after confirmation, and admit
only epoch-1 bus chunks. Both receivers can stage resumed bytes before confirmation. This rejects old
bus sends held during hotspot setup without dropping resumed download data that
overtakes confirmation. Other epoch values/types are invalid. Repeated resync messages
reuse the frozen offset and never restart the timeout or rewind a second time.
Offsets are strict integers from zero through the transfer size; the sender also
rejects an offset beyond the bytes it attempted to send. Ordinary progress acks
cannot substitute for the receiver's explicit resume offset. The sender rebuilds
its SHA-256 from the source prefix before sending the remaining bytes, so the
final digest still covers every file byte exactly once. The rehash sends
nothing and a source read can take long, so from the echo on, whenever the
receiver has heard nothing from the sender for 10 s, the sender repeats its
`bus_resume` echo with the same offset: through the rehash, through a pending
source read, and after the return to data. The receiver counts an agreeing
repeat as activity for its idle budget; the repeat neither restarts the resync
budget nor rewinds anything, and a disagreeing one is invalid as before. The
echo never stands in for a source that is not coming back: a single source
read that returns nothing for 30 s has stalled and ends the transfer. A digest
mismatch fails as before. A lane EOF after the final ack remains harmless; a
sender missing that ack can still request the receiver's fully staged offset.

Both the offset exchange and its confirmation have the existing 30 s idle
budget, measured from the first resync signal without extension by duplicates
or late lane traffic. An unanswered resync, bus failure, cancel, or a superseding
begin removes staging as before. Transfers that never opened a lane retain the
v1 bus behavior. These messages use the unreleased bit 14 lane contract and add
no capability or plugin route. The phone drops its Wi-Fi tag and resets its time
estimate as soon as resync starts.

##### Lane states on the wire

Each side of a transfer is in exactly one of these states; what it admits is all
the peer can observe.

| State | Entered by | Admits | Left by |
|---|---|---|---|
| Bus | every transfer starts here; a declined or unproven lane keeps it here | bus chunks with `busEpoch` 0 | a completed sealed handshake that is activated (shared lane connect, or the `lane_switch` / `lane_resume` upgrade) |
| Lane | handshake completed and activated | lane frames only; bus chunks are ignored | lane EOF or error, an idle lane, camera takeover, the hotspot budget, or the peer's `lane_resync` / `bus_resume` |
| Resync pending | `lane_resync` sent or received, including for a proven lane that broke before activation | nothing | the receiver's `bus_resume` snapshot; 30 s without it ends the transfer |
| Resync offered | the receiver froze its offset | bus chunks with `busEpoch` 1 | the sender's `bus_resume` echo, within the same 30 s |
| Resync confirmed | the echo matched the snapshot | bus chunks with `busEpoch` 1 | the terminator, cancel, link loss or the idle timeout; the sender's repeated echo, through its prefix rehash and any slow source read after it, keeps the idle timeout from ending a progressing rewind |

Only a side holding proof of the handshake may start a resync: its own completed
handshake, or the peer's authenticated `lane_resync` / `bus_resume`, which can only
follow one. A lane that never proved itself leaves the transfer on the bus with
nothing to resend. Terminators are decided by size and SHA-256 alone: an
`upload_end` or `download_end` that arrives in any resync state is verified against
the staged bytes, because the sender only sends it after a full acknowledgement and
a resync cannot change what was written.

##### Phone hotspot lane

Both hubs announce `GLASSES_FILES_HOTSPOT` (`1 << 15`). Only peers with this
bit use the following messages on the existing private request/result routes.
There is no plugin capability. A transfer first tries the shared-network lane;
when that is unavailable or declined, at least 3.5 MiB remaining (about 20 s
over Bluetooth) qualifies for a phone LocalOnlyHotspot. Bluetooth starts at once
and continues throughout hotspot setup. Camera activity vetoes the join.

The phone requests Nearby Wi-Fi Devices (API 33+) or fine location (API 30–32)
only from the files screen, once per visit, when qualifying work needs it.
Denial, unsupported hotspot security, bridge failure, or setup exceeding 25 s
leaves the transfer on Bluetooth. No second hotspot setup occurs within that transfer.
After `onStarted`, the phone waits at most 5 s, within the original 25 s budget,
for an up Wi-Fi/AP interface to own a new private IPv4 gateway address outside
its client subnet before sending the offer. Existing addresses and cellular/VPN
interfaces cannot establish readiness; timeout closes the reservation.

Request `hotspot_offer` contains `{transferId, batchId, ssid, passphrase,
security}` and optional `clientNetwork: {host, prefix}` (literal IPv4 and
integer prefix 0?32). The phone snapshots its client subnet before starting the
hotspot; the glasses refuse a join if their current address belongs to it,
even when opening the shared lane failed. IDs use the existing ID rules; SSID is nonblank, at most 32 UTF-8
bytes, without control characters; security is `open`, `wpa2`, or `wpa3`.
Open requires an empty passphrase; WPA2/WPA3 require 8–128 characters, matching
the existing join bridge. Credentials and lane keys stay in memory and on the
private bus, never in Nexus logs, storage, or notifications. The existing
`connectWifiNetwork` bridge request file and Android's saved-network entry are
accepted exceptions, as for camera `lohs_reverse`.
On API 36+, files use the public configurable LocalOnlyHotspot API, preferring
5 GHz when supported to avoid missing 2.4 GHz scan results during Bluetooth
uploads. Android still generates the credentials and security configuration.
Older phones retain the default reservation. Failure still leaves
Bluetooth running; this does not change camera hotspot configuration.

The glasses join through that bridge under the hub's existing Wi-Fi ownership,
then bind their existing lane server only to the joined hotspot IPv4 address.
Files first require the API-32-only `wifi_connect_files` bridge to confirm the
exact requested SSID and completed association, using a nonce-scoped app-created
boolean receipt. The helper requests a scan before connecting and never writes
network identifiers into its response or logs. A saved network auto-joined after
radio-on cannot establish readiness. The app then checks link properties despite
background SSID redaction: an IPv4 address and default-route gateway must be present,
the address must differ from the pre-join address and be outside `clientNetwork`.
Only the same batch may reuse its retained address/gateway pair without an
address change. Release clears that pair. Files require both the exact target
confirmation and the lease predicate. One prepared connect waits for a recent
scan containing the target before issuing the connect, then lets association
finish inside the original 20 s glasses deadline and 25 s phone setup budget.
Repeated shell requests cannot cancel the scan or reconfigure an in-flight join. The camera keeps
its existing SSID-based bridge wait and 15 s timeout. The authenticated lane
handshake is still required before any transfer upgrade.
Result `hotspot_ready` contains `{transferId, lane: {host, port, key}, gateway}`;
`gateway` is a literal IPv4 address. The phone connects from that local hotspot
gateway address, avoiding its Wi-Fi client network and cellular routing. This
direction reuses the existing server, one-phone proof, Wi-Fi lock and sealed
hello/Ack(0) handshake unchanged, with a fresh key for every transfer.
Result `hotspot_failed` `{transferId}` leaves Bluetooth running.

After proof, request `lane_switch` `{transferId}` freezes an upload receiver's
completed staging offset; result `lane_resume` `{transferId, staged}` reports
it and request `lane_resume` echoes it before the sender continues on the lane.
For downloads the phone freezes its receiver on its serial inbox and sends
request `lane_resume`; the glasses sender echoes result `lane_resume` and
rewinds. Offsets are strict integers within the file and attempted-send bounds.
The receiver rejects late bus chunks after its snapshot; lane frames may
overtake the confirmation. The sender rehashes its source prefix exactly as
for bus resync, repeating its `lane_resume` echo whenever the receiver has
heard nothing from it for 10 s, through the rehash and any slow source read
after it, which the receiver counts as activity. A lost proven lane uses the
existing irreversible lane-to-bus resync; it never attempts another upgrade in
that transfer.

One reservation and `batchId` serve a batch, with fresh lanes per transfer.
After 35 s idle, request `hotspot_release` `{batchId}` releases the glasses
lease and the phone closes its reservation. An independent glasses watchdog
also releases abandoned batches. Android can auto-rejoin the previous saved
network after the hotspot disappears. Wi-Fi enabled by Nexus is released
through the hub's existing ownership reconciliation; an active camera keeps
the radio. Camera takeover also notifies the phone during batch idle, releasing
its reservation immediately. After reconciliation, a separate cleanup waits up to 45 s
for the retained hotspot lease to disappear (or Wi-Fi to turn off), then submits
the fixed, no-argument `wifi_cleanup_files` bridge command.
Only batches that submitted a bridge join request are eligible, including failed
joins that might have saved an entry. Repeated release/expiry cannot forget twice;
camera takeover, link teardown and replacement batches use the same release path.
The API-32 helper records only numeric network IDs created by `wifi_connect_files`
and creation timestamps in a shell-owned file, bounded to eight entries and 1024 bytes.
Each record is bound to the current boot ID and `system_server` PID/start tick, the
API-32 WifiConfigManager allocation lifetime. Unknown lifetime proof prevents deletion;
legacy records and records from other lifetimes are discarded without forgetting.
It never adopts preexisting camera/user entries, even if their SSID matches. Cleanup
rechecks the lifetime before forgetting and always retains the currently connected ID,
regardless of age. Same-lifetime records are removed only after verified absence. Hub
start/batch end and helper start/30-second maintenance retry cleanup, so app process
death or an early cleanup deadline cannot discard the obligation.
Other Android versions, unknown helper commands and unconfirmed results mean
not forgotten; they never fail a transfer or block ownership reconciliation.
The current helper version is `2026-10-31.1`; its existing APK self-update and normal
re-arm paths are unchanged. No SSID, passphrase, BSSID, or device identity is logged
or stored by cleanup. Outcome-only receipts are `<nonce>.connect-result` for the
files target confirmation and `<nonce>.files-result` for numeric cleanup.
The transfer card and notification show Wi-Fi only after lane data
has actually been acknowledged or staged.

Measured on an S23 with
Rokid glasses on the same home network: 20 MiB in 1.1-1.7 s, 300 MiB in 10.7 s,
against about 28 s for 5 MiB over Bluetooth.

## Audio lease v1

Glasses mic PCM arrives ON THE PHONE via CXR-L (`setCXRAudioCbk` +
`startAudioStream(CXR_AUDIO_PCM=1)`, format 16 kHz / mono / PCM16 LE, variable
buffer sizes ~3.2 KB ≈ 100 ms). The phone hub owns the stream; the primary
consumer is a phone-side client — delivery is then local AIDL (`onBinaryMessage`,
zero bus transport). A glasses-side leaseholder is allowed and rides SPP binary
frames. Copy the exact CxrGlobal usage from Relay's `CxrBufferedAudioCapture.kt`.

Paths (single leaseholder at a time):

- `/audio/lease/acquire` `{}` → reply `{granted:true, leaseId, sampleRate:16000,
  channels:1, encoding:"pcm16le"}` or `{granted:false, reason:"BUSY"|"NO_CXR"|"START_FAILED"}`.
- `/audio/lease/release` `{leaseId}` → reply `{released:true}`.
- `/audio/frames` — binary frames to the leaseholder only: meta
  `{leaseId, seq, elapsedRealtime, pluginId}`, data = raw PCM buffer as received.
  `seq` monotonic; receiver detects gaps. Each frame envelope's `id` MUST be
  unique (`leaseId:seq`) — the plugin client dedups inbound events by envelope
  `id`, so a constant `id` collapses the whole stream to a single frame. For a
  local plugin holder the payload also carries `pluginId` (the client drops
  events whose `pluginId` does not match).
- `/audio/lease/revoked` `{leaseId, reason:"LINK_DOWN"|"USER_STOPPED"}` — hub →
  holder when CXR-L drops mid-lease or the owner presses **Stop** for a
  background listener on the phone (the hub stops the stream).

Audio request replies use the request path with `/reply` appended:
`/audio/lease/acquire/reply` and `/audio/lease/release/reply`.

Hub lifecycle: acquire → `setInterruptAiWake(true)`, `setCXRAudioCbk(cbk)`,
`startAudioStream(1)`; release / holder binder death / CXR drop →
`stopAudioStream()`, `setCXRAudioCbk(null)`, `setInterruptAiWake(false)`.
Binder-death auto-release is mandatory (no orphan stream). No phone
`RECORD_AUDIO` needed for the CXR PCM path (validated by Relay). The
glasses-side mic DSP beamforms toward the wearer and gates when the glasses are
unworn, so a lease acquired while unworn streams near-silence — this is a
hardware property, not a bus fault. Plugins consume this through the SDK's
`nexusAudioSession(callbacks)`; the raw `/audio/*` paths above are the wire
contract behind it.

An ACTIVE local plugin holder may use the lifecycle `detach:true` transition;
pending or remote/internal leases never qualify. The lease remains owned by the
same plugin while backgrounded and continues to occupy the single arbitrator,
so every other raw-audio or STT acquire is refused as busy. Lease termination
atomically bounds that background lifetime and triggers the finalising close
described in “External plugin lifecycle v1”.

## STT v1

Speech-to-text is a separate derived-sensitive-data capability. A plugin may
request `stt` without requesting `microphone`: the hub owns the engine,
credentials, glasses PCM, and raw audio lease, while the plugin receives text
only. Both plugin-to-hub request paths require an approved `stt` grant:

Which engine transcribes is the user's business, not the plugin's. A session
may be served by a cloud provider or by the phone's own recognizer — which
takes no credentials and is what a fresh install starts on. The wire contract
below is identical either way, so plugins must not infer engine, cost, or
where the audio went from anything they receive.

- `/stt/session/start` payload
  `{"version":1,"mode":"utterance","language":"fr"}`. `language` is optional
  and, when recognized, is a `TranscriptionLanguage` ID. An absent or unknown
  ID uses the hub's configured language. Version 1 supports only `utterance`;
  `continuous` is reserved.
- `/stt/session/stop` payload `{"sessionId":"<uuid>"}`. Stop is idempotent. A
  missing, wrong, stale, or differently owned session ID has no effect and
  still receives `{"stopped":true}`.

Replies append `/reply` and retain the request envelope ID:

```json
{"accepted":true,"sessionId":"<uuid>","realtime":true,"pluginId":"holder"}
```

or:

```json
{"accepted":false,"reason":"BUSY","pluginId":"holder"}
```

Start denial reasons are exactly `BUSY`, `NO_LINK`, `NOT_READY`,
`START_FAILED`, and `INVALID_REQUEST`. Unknown `version` or `mode` produces
`INVALID_REQUEST`. `realtime` tells the client whether partial hypotheses will
stream; buffered engines normally emit only the final result. Stop replies are
`{"stopped":true,"pluginId":"holder"}`.

The hub sends the following JSON events only to the callback binder that owns
the session. Every payload includes `pluginId` matching that verified holder:

- `/stt/state`
  `{"version":1,"sessionId":"<uuid>","state":"listening","pluginId":"holder"}`.
  State is `listening`, `recognizing`, or `processing`; event IDs are
  `<sessionId>:s<n>`.
- `/stt/partial`
  `{"version":1,"sessionId":"<uuid>","text":"...","seq":0,"pluginId":"holder"}`.
  Realtime engines only; `seq` is monotonic and the event ID is
  `<sessionId>:p<seq>`.
- `/stt/final`
  `{"version":1,"sessionId":"<uuid>","text":"...","pluginId":"holder"}` with
  event ID `<sessionId>:final`.
- `/stt/session/ended`
  `{"version":1,"sessionId":"<uuid>","reason":"completed","pluginId":"holder"}`
  with event ID `<sessionId>:ended`.

Ended reasons are exactly `completed`, `cancelled`, `no_speech`, `error`,
`link_lost`, and `revoked`. An ended event may add:

```json
{
  "error": {
    "kind": "NETWORK",
    "provider": "OpenAI",
    "detail": "Provider network request failed"
  }
}
```

`error.kind` is the corresponding `SttErrorKind` enum name. `provider` and
`detail` are optional, and detail is diagnostic-only and transcript-free.

There is one speech session globally. Plugin sessions and the hub-owned Speech
settings dictation test use the same `SpeechSessionManager`, so either makes a
start from the other return `BUSY`. Speech also acquires the existing raw audio
lease internally: an active `microphone` holder makes STT return `BUSY`, and a
capturing speech session makes raw audio acquisition return `BUSY`.

The internal lease is released at the voice endpoint rather than at the end of
the session, so the microphone stops the moment the speaker stops. A session in
`processing` no longer holds the lease: raw audio acquisition succeeds again
while the transcript is still in flight, and losing the glasses link at that
point ends neither the session nor the pending result. Starting another speech
session still returns `BUSY` until the current one ends.

Ownership is the verified plugin principal plus callback binder, never a
caller-supplied plugin ID. A stop from another principal is treated as stale.
Binder death, unregister, or grant revocation cancels the session. Grant
revocation attempts a final targeted `revoked` event while the binder is still
alive; dead/unregistered binders are only cleaned up. Link loss ends the
session with `link_lost`.

Transcript privacy is a routing invariant. Partial and final text is never
broadcast, forwarded to glasses, queued for a sleeping client, or written to
the hub log. The developer `PluginBusJournal` records only direction, path,
size, verdict, and bounded routing reason, never JSON payload contents.

STT is additive and the plugin API remains version 3; there is no AIDL change.
Older hubs do not know the strict `stt` descriptor value and therefore reject
such plugins rather than degrading transparently. Adding `stt` to an existing
plugin's requested capability set also returns its signer-bound grant to
Pending until the user re-approves it.

## TTS protocol v1

Text-to-speech is a separate capability whose renderer is the phone's own
speech engine: the hub synthesizes every utterance with the language, voice and speed
the wearer picked in Settings → Voice, and the sound reaches the wearer over
the Bluetooth audio route — the glasses' link, or earbuds if any are in. The
phone's own loudspeaker never plays speech; when no external ear is available
the hub waits a few seconds for the audio link to wake, then drops the
utterance with an `UNAVAILABLE` done event rather than talking into the room.
A plugin requests `tts` and may receive `/tts/started` and `/tts/done`; both
command paths require an approved `tts` grant.

The speech language defaults to the wearer's Settings → Voice choice, independently
of the phone UI and recognition language. Following the phone language remains the
default. An explicit `lang` in a speech request takes precedence; a saved voice in
another language cannot override it.

The plugin sends JSON with no binary attachment:

- `/tts/speak` payload `{"utteranceId":"<opaque>","text":"Hello"}`.
  `utteranceId` is the sender's name for this utterance — a message key, a row
  id, anything it already uses — and comes back on every event about it, so an
  answer never has to be matched by timing. It must be nonblank and at most 64
  characters; the SDK invents one when the caller does not care. Newline runs
  in `text` become spaces, then the text is trimmed. The normalized text must
  be nonblank and at most 1024 characters — the same budget a notice body
  gets, so anything a plugin may put on the display it may also read out.
  Treat it as a ceiling rather than an invitation: a full one is about a
  minute of talking at someone who is doing something else.
- `/tts/stop` payload `{"utteranceId":"<opaque>"}`. Only the plugin that owns
  the current matching utterance can stop it; stale, wrong, or differently
  owned IDs have no effect.

The phone validates and normalizes each command, injects the verified
`ownerPluginId`, and dispatches it to its own engine under a private engine
ID, so a plugin utterance ID can never address another plugin's engine
request. A plugin never supplies or controls that owner.

`/tts/cancel` is an empty phone-hub-to-glasses-hub command and is neither a
plugin send path nor a plugin receive prefix. Current phones no longer send
it — speech no longer plays on the glasses' engine — but the glasses hub
keeps honoring it from older phones. The phone-local equivalent still holds:
an audio-lease grant silences current speech, because an open microphone
would hear the voice and feed it into dictation.

The phone produces owner-scoped events and delivers each one only to the live
callback binder for that approved plugin:

- `/tts/started` payload `{"utteranceId":"<opaque>"}`.
- `/tts/done` payload
  `{"utteranceId":"<opaque>","reason":"COMPLETED"}`. Reason is exactly
  `COMPLETED`, `STOPPED`, `PREEMPTED`, `CANCELLED`, or `UNAVAILABLE`.

Every accepted speak produces exactly one `/tts/done`, including a request
the phone engine cannot render or that dies during playback. A new accepted
speak while one is current reports `PREEMPTED` for the old utterance; the
engine holds a single slot. A successful owner stop reports `STOPPED`. Normal
completion reports `COMPLETED`. An utterance that never finds a safe audio
route reports `UNAVAILABLE`. An audio-lease grant reports `CANCELLED` for the
current utterance: the platform needed the microphone, so the utterance is
discarded rather than paused and releasing the lease does not resume it.

The glasses hub still carries its own renderer — a lazy binding to
`com.rokid.os.sprite.assistserver/com.rokid.os.sprite.tts.TtsService` with
action `com.rokid.os.sprite.tts.TTS_SERVICE`, package visibility for which is
a required part of the glasses manifest — but current phones never use it:
its voice only really speaks English and Chinese and spells everything else
out. It remains for older phone hubs that still forward speech. That hub does
not call `updateTtsParam`, change voice or speed, or write system properties;
those settings belong to the device assistant.

Speak and stop share a per-plugin budget of five commands in any one-second
window. Invalid shapes, binary payloads, overlong ids, or invalid normalized
text return `INVALID_TTS`; budget exhaustion returns `TTS_RATE_LIMITED`. A
plugin whose `tts` grant is missing or not yet approved is denied
`CAPABILITY_REQUIRED_TTS`, exactly as every other capability answers, so a
forgotten grant never reads as broken hardware. `CAPABILITY_NOT_AVAILABLE` no
longer occurs on current hubs — speaking does not require the glasses — but
phones older than 1.2.3 still answer it when no glasses renderer is
available, so clients keep handling it.

TTS is additive and the plugin API remains version 3; there is no AIDL change.
The glasses capability bit is `512`, and the capabilities payload still
carries `ttsVersion`, which current phones ignore: the contract always
promised speech could be produced somewhere else without a plugin noticing,
and since 1.2.3 it is — on the phone, unconditionally.

## Glasses audio relay v1

This trusted hub-to-hub protocol uses a **separate insecure RFCOMM socket**:
glasses server, service `RokidBusAudio`, UUID `3fd6b1e2-9a47-4c0b-8e5d-71c2a9f0b4d8`.
It reuses the Mutual handshake and Authenticated frames of Authenticated SPP
transport v1 verbatim, with the same pairing key, fresh nonces and independent
per-socket frame keys. One authenticated audio session is admitted at a time;
additional sockets are closed. This socket carries no bus traffic, and never
changes `SPP_DATA_UP`. The bus UUID, API version and transport protocol are unchanged.

The phone connects only while its off-by-default **Glasses sound in earbuds**
setting is enabled, its winning media output is an external non-glasses headset,
the current glasses announcement includes `GLASSES_AUDIO_RELAY` (`1 << 18`), and
the authenticated bus data plane is up. Phone speaker and glasses A2DP routes
disable capture. There is no plugin capability, grant, SDK API or receive prefix.
Both hubs drop `/core/audio-relay` and every `/core/audio-relay/*` envelope arriving
on the bus socket before dispatch. Audio and keepalives never use CXR, Wi-Fi,
the files lane or the bus socket.

Payload version is `v:1` for start, ready, status and error. Keepalive and stop
carry `{}`. Binary frame metadata uses the envelope's existing `v:1`.

| Direction | Path suffix under `/core/audio-relay` | Payload |
|---|---|---|
| phone → glasses | `/start` | `{"v":1,"codecs":["opus"],"keepaliveMs":2000}`; first envelope within 3 seconds of authenticated Ready |
| glasses → phone | `/ready` | `{"v":1,"codec":"opus","sampleRate":48000,"channels":1,"frameMs":20,"packetsPerFrame":2,"csd0":"<base64>","csd1":"<base64>","csd2":"<base64>"}` |
| glasses → phone | `/frame` | Binary data: 1..4 packets, each `[u16 BE length][packet]`, total ≤ 4096 bytes; nonempty packets only. Metadata `{"seq":0,"ms":12345}`, id `ar-0`; seq starts at 0 and increases by one per frame, ms is elapsedRealtime of its first packet |
| glasses → phone | `/status` | `{"v":1,"seq":-1,"silent":true}` every 2 seconds and each silence transition; seq is last frame sequence, -1 before any frame |
| glasses → phone | `/error` | `{"v":1,"code":"BRIDGE_UNAVAILABLE"}` then close; codes: `BRIDGE_UNAVAILABLE`, `CAPTURE_FAILED`, `ENCODER_UNAVAILABLE`, `BUSY`, `UNSUPPORTED` |
| phone → glasses | `/keepalive` | `{}` every 2 seconds |
| phone → glasses | `/stop` | `{}` then close; socket EOF is also a stop |

Contract validation additionally accepts a distinct `pcm16` ready shape (16000 Hz,
mono, 20 ms, two packets per frame, no CSD fields) and start codec lists containing
`opus` and/or `pcm16`, without duplicates. v1 implements Opus capture/playback only.
Opus CSDs are three nonempty base64 buffers, each at most 4096 decoded bytes.
Unknown versions/codecs, invalid types or configuration bounds are rejected.
Sequence values are integers up to 2147483647; frame timestamps are nonnegative.

| Contract constant | Value |
|---|---|
| `START_TIMEOUT_MS` | 3000 |
| `CAPTURE_ATTACH_TIMEOUT_MS` | 5000 |
| `KEEPALIVE_INTERVAL_MS` | 2000 |
| `PEER_TIMEOUT_MS` | 6000 (both directions) |
| `LOCAL_KEEPALIVE_INTERVAL_MS` | 1000 |
| `LOCAL_KEEPALIVE_TIMEOUT_MS` | 5000 |
| `JITTER_PRIME_FRAMES` | 4 |
| `JITTER_MAX_FRAMES` | 8 |
| `SILENCE_PEAK` | 16 |
| `SILENCE_HOLD_BLOCKS` | 25 |

Capture is shell-owned REMOTE_SUBMIX; the app owns Bluetooth. Closing the audio
socket tears down capture and restores the glasses speaker. Scheduled peer
watchdogs close sockets even when reads block. No glasses volume is written.
The phone uses its media volume. Its player checks that playback never routes
back to the glasses. Local shell-to-app capture IPC is private implementation
detail documented in `GlassesAudioRelayContract`, not a bus transport.

## Hub recovery hotspot v1

`/core/repair/hotspot` is authenticated hub-to-hub control. It is reserved under
`/core`: no plugin may send, subscribe to, or receive these messages. Payloads
and generated network identifiers or credentials must never enter logs, journals,
preferences, the clipboard, or plugin callbacks.

While the phone has its hotspot permission, it advertises `hotspotRecoveryVersion: 1` in its existing
`/glasses/repair/config` payload. Absent or unknown versions disable this path.
Each envelope uses a fresh 32-character lowercase hexadecimal `id`, shared by
every message in that recovery attempt. Binary payloads are rejected.

- Glasses to phone: `{version: 1, kind: "request", automatic: boolean}` asks for
  the existing local-only hotspot reservation. Automatic requests obey the
  owner's auto-repair setting on both hubs. A busy file/camera session or missing
  phone permission returns `unavailable`, without replacing its reservation.
  A duplicate request for the active id retains the same reservation and replays
  its offer once ready, without extending the attempt's deadline.
- Phone to glasses: `{version: 1, kind: "offer", ssid, passphrase, security}`
  carries an in-memory WPA2/WPA3 offer. The glasses join through Android's
  temporary network API, without using the command bridge.
- Either direction: `{version: 1, kind: "release"}` from the glasses or
  `{version: 1, kind: "unavailable"}` from the phone ends that attempt only.
  Stale ids cannot close a later attempt.

The attempt expires within three minutes, including hotspot startup, Android
consent, association and re-arm. The foreground glasses activity is private and
secure; it retains the exact requested `Network` until the existing paired TLS
arm reports its bridge measurement. `READY` alone is insufficient: recovery
succeeds only when that arm recorded the command bridge running. ADB credentials
are reused, never paired again implicitly. Network loss, link loss, user Back,
disabled automatic repair, or setup/camera takeover ends the attempt. Radio
release uses the existing Wi-Fi ownership reconciliation, preserving another
owner's active session. Automatic attempts are bounded to one per boot and never
wake a sleeping display to start recovery.

## Appendix: historical protocol versions

Everything in this appendix is historical and must not be implemented as the
current contract. API version 3 and the main sections above are authoritative.

### Historical Round A / API v1

The first contract returned API version 1. `IBusCallback` exposed only
`onMessage` and `onLinkState`; `IBusService` exposed only `apiVersion`,
`register`, `unregister`, `send`, and `linkState`. Binary was a temporary
`payload.bin` base64 placeholder, raw binary frames were explicitly out of
scope, and the HTTP proxy described base64 chunks in JSON. Those forms are
superseded.

### Historical API v2

API version 2 appended `onBinaryMessage` and `sendBinary` without changing the
existing Binder transaction order. It introduced the raw SPP binary frame and
moved every HTTP reply chunk, terminal marker, and error to raw binary data with
JSON metadata. API version 3 later appended plugin registration and capability
reporting; the full current AIDL appears in the main contract.
