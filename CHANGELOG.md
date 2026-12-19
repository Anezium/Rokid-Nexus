# Changelog

## 2.6.5

Update both Nexus hubs together. Install Lens 1.2.1 for the new Bluetooth preview.

- When a VPN blocks local camera video, Lens can now request individual images over Bluetooth. The preview refreshes more slowly than Wi-Fi video and leaves VPN settings unchanged.
- The glasses now wait for a usable network before retrying background wireless debugging recovery. This avoids repeated retries when Wi-Fi is on but disconnected.
- PhotoSync has been retired. Use Hi Rokid to sync captures. The Nexus Files browser remains available.
- Reduced repeated work when rendering the glasses interface and removed unused hub code and dependencies.

## 2.6.4

The phone and glasses hubs move to 2.6.4 together. The phone hub has no
functional change in this release.

### Glasses hub

- Long song titles in the Lyrics HUD now scroll at a steady pace with time
  to read both ends. Lyric updates no longer restart the scroll for the
  same title. Other HUD titles and the existing title length limit are
  unchanged (#123).

## 2.6.3

Update the glasses hub to move synced lyrics higher or change their size, with
Lyrics 1.0.4 on the phone. Both hubs move to 2.6.3 together; the phone hub has
no change of its own. Plugin developers get SDK 0.28.0. Older hubs keep the
centered layout and ignore the new settings. Asked for in #117.

### Glasses hub

- **Lyrics placement and size.** A timed-lines surface can ask for its active
  line near the top of the HUD, with the next line right under it and the
  footer kept at the bottom, and for a small, normal or large text size. Long
  lines still shrink to fit. The default stays the centered layout.

### SDK 0.28.0

- `NexusTimedLines.placement` (`CENTER` or `TOP`) and
  `NexusTimedLines.textSize` (`SMALL`, `NORMAL` or `LARGE`). Defaults are left
  off the wire, so an older glasses hub keeps the centered layout. See
  [Timed lines](docs/PLUGIN_SDK.md#timed-lines).

### Plugins

- **Lyrics 1.0.4**: **Position on glasses** (Middle or Higher) and **Text size**
  (Small, Normal or Large) in the plugin settings. A change re-lays out the
  lyrics already on the glasses. Its own changelog is in
  `plugins/lyrics/CHANGELOG.md`.

## 2.6.2

Update both hubs together to get the glasses check. The phone warning works
with glasses hub 2.6.1 and older; an older glasses hub simply does not report
its animation settings. Plugins and SDK are unchanged.

### Phone hub

- **Warns when animations are turned off.** With the Developer options
  animation scales set to 0, Hi Rokid's authorization screen closes by itself
  and Rokid's assistant crashes right after "Hi Rokid". Settings, under
  **Authorize Hi Rokid**, and the onboarding authorize step now say so and name
  the scales to set back to 1x; the console repeats it when authorization comes
  back canceled.
- **Check accessibility services** also reports animation scales turned off on
  the glasses, with the adb command that restores each one.

### Glasses hub

- Reports its animation scales to the phone's accessibility check.

## 2.6.1

### Phone hub

- **Dictation with the phone's own speech engine.** Glasses dictation, such as
  a voice reply in Meta Messages, failed with the Android engine on phones
  whose default voice input is the maker's own service, and installing
  Google's speech service did not help. The hub could not see any installed
  speech recognizer, so it never found Google's, the one that reads the glasses
  microphone. It now finds it; install Speech Recognition & Synthesis from
  Google if your phone does not already have it. When no recognizer fits, the
  console says so and suggests Google's service or a cloud engine.

Update the phone hub to receive this fix. Glasses hub 2.6.0 remains
compatible; the 2.6.1 glasses APK has only a version bump. Plugins and SDK are
unchanged.

## 2.6.0

Update both hubs together for section captions on launcher pages. LINE Messages
0.2.0 and Meta Messages 0.2.0 ship alongside with pinned contacts. Plugin
developers get SDK 0.27.0. Hubs 2.5.0 and older remain compatible: a pair where
one hub is older draws the same pages without the captions.

### Glasses hub

- **Section captions in page lists.** A plugin can title a group of rows, such
  as **Pinned** and **Recent** in a messaging app. The caption is drawn above
  its first row and is never selectable: the focus, the `n/m` counter and the
  hints count only the rows.

### Phone hub

- Carries row sections to the glasses at launcher bundle 9 and removes them
  for an older glasses hub.

### SDK 0.27.0

- `PageRow.section`: an optional caption, up to 40 characters, drawn above the
  row. `NexusPluginClient.supportsRowSections()` says whether the pair draws
  it; the SDK drops the field for older pairs, so the same page works
  everywhere. Launcher bundle 9.

### Plugins

- **LINE Messages 0.2.0** and **Meta Messages 0.2.0**: pin contacts. Choose
  the conversations you want first in the plugin settings, in your order; the
  glasses list shows them under **Pinned**, then the most recent conversations
  under **Recent**. Meta keeps one list per service. Their own changelogs are
  in `plugins/line/CHANGELOG.md` and `plugins/meta/CHANGELOG.md`.

## 2.5.0

Update both Nexus hubs together for recovery through the phone. Older hubs keep
their existing Wi-Fi repair behaviour. Plugins and SDK 0.26.0 are unchanged by
this hub release.

### Glasses hub

- **Recover after a restart away from saved Wi-Fi.** With **Auto-repair at boot**
  enabled, Nexus can temporarily join a local hotspot created by the phone to
  restore its command bridge, used by Glasses sound in earbuds and other shell
  features. Keep the phone hub running and Bluetooth connected. No Internet
  connection or manual hotspot setup is needed; a known Wi-Fi network still uses
  the usual repair path. Initial glasses setup and ADB pairing remain required.
- Android's connection confirmation may appear briefly on the glasses. Nexus
  handles the requested network, checks that the bridge is running, and releases
  the temporary connection and hotspot. Automatic recovery makes one attempt per
  boot, limited to three minutes; **Repair now** permits a fresh attempt.

### Phone hub

- Requests the Wi-Fi permission needed for phone-assisted recovery once when
  opening or starting the enabled hub with automatic repair on. Denial leaves the
  hub usable; enabling automatic repair or choosing **Repair now** can request it
  again. On Android 12 and earlier this is a location permission; the glasses also
  need precise location permission and location services enabled to join the
  temporary network.
- Recovery shares Nexus's existing hotspot with files and camera use, respects
  cancellation and Bluetooth loss, and handles duplicate requests without
  restarting the active attempt.
- Dictation logs retain the speech engine's cause when recognition ends, with
  the Android recognizer error code when glasses audio cannot be read, so support
  can distinguish a microphone permission problem, an incompatible speech service
  and a lost connection.

## 2.4.0

Update both hubs together. LINE Messages 0.1.0 ships alongside and needs hubs
2.4.0 for one behaviour below; Meta Messages 0.1.1 brings its own icon. Plugin
developers get SDK 0.26.0. Hubs 2.2.x and 2.3.0 remain compatible with each
other and with 2.4.0.

### Glasses hub

- **A refused message stays yours to send.** When a messaging plugin refuses a
  send before anything left the phone (LINE Messages does this for a chat
  without an encryption key), the composer keeps the draft ready and Send
  available, instead of showing "unconfirmed" and asking you to check on the
  phone. Plugins that cannot tell what happened still get the cautious
  behaviour.
- **Dictate stays after silence.** A dictation that heard nothing, or that you
  cancelled, puts the focus on Type but keeps the glasses microphone on offer.
  Only a microphone that is busy, unavailable or disconnected turns Dictate
  off until the next try.

### SDK 0.26.0

- `NexusPageResult.CODE_NOT_SENT` (`not_sent`): the optional code a page
  provider puts on a rejected compose send to say nothing was handed over, so
  the hub keeps the draft sendable. Older hubs ignore the code. No wire bump.

### Plugins

- **LINE Messages 0.1.0**, new: LINE conversations on the glasses, replies by
  dictation or the phone keyboard, photos from the glasses camera, all sent
  with Letter Sealing. Its own changelog is in `plugins/line/CHANGELOG.md`.
- **Meta Messages 0.1.1**: the Meta mark on the glasses launcher and as the
  Android app icon.

## 2.3.0

Update both hubs together to get the new setting; 2.2.x hubs stay compatible
with each other and with 2.3.0, without it. Plugins and SDK are unchanged.

### Glasses hub

- **Larger text.** A new phone setting, Settings > Display > Glasses launcher >
  **Larger text**, scales the text of the launcher pages: Normal, Large (one
  quarter bigger) or Extra large (half again as big). Home, Applications,
  Notifications, conversations, documents, media and navigation pages all
  follow it, and a page that is open redraws in place when you change it.
  Notices, pins, activity islands, the navigation island and the Classic
  launcher keep their size. Asked for by a wearer with low vision.

### Phone hub

- The Larger text choice lives with the other glasses display settings and is
  sent to the glasses with the HUD position, so older glasses simply ignore it.
- Onboarding says plainly that ADB debugging has to be on in the Hi Rokid app
  before Automatic setup, repeats it when setup cannot finish, and no longer
  cuts that advice off after one line.

## 2.2.2

### Phone hub

- **Keyboard prompt on Android 11 and 12.** When the glasses ask for text and
  the keyboard screen cannot open by itself, the phone offers it through a
  notification. That notification was silently skipped on Android 11 and 12,
  because the hub checked a notification permission that only exists from
  Android 13. Grant "Display over other apps" to Nexus and it opens directly;
  otherwise the notification now appears.
- **Glasses sound in earbuds on Android 11 and 12.** The switch stayed on
  "Waiting for earbuds" while media already played in the earbuds, because the
  glasses remain listed as an audio output on those versions. Before Android 13
  the relay now starts as soon as an identified output other than the glasses is
  present, and it refuses an output whose Bluetooth address is unknown so the
  glasses' own sound is never fed back to them.
- Removed the unused in-process plugin host left over from before plugins
  became separate APKs. No behaviour change.

Update the phone hub to receive these fixes. Glasses hub 2.2.0 and 2.2.1 remain
compatible; the 2.2.2 glasses APK has only a version bump. Plugins and SDK are
unchanged.

## 2.2.1

### Phone hub

- Recover from GitHub release downloads failing with HTTP 502, 503, 504 or a
  timeout. Nexus retries the exact release and APK once through GitHub's asset
  API, covering phone updates, glasses updates and GitHub-hosted Store plugins.
- Cancellation remains available during the fallback. A partial download is
  restarted, and the existing APK hash, package and signature checks still run
  before installation.

Update the phone hub to receive this fix. Glasses hub 2.2.0 remains compatible;
the 2.2.1 glasses APK has only a version bump. Plugins and SDK are unchanged.

## 2.2.0

Update both Nexus hubs together. Meta Messages 0.1.0 ships alongside and needs
hubs 2.2.0. Plugin developers get SDK 0.25.0. Hubs 2.0.x remain compatible with
each other and with 2.2.0, without the features below.

### Glasses hub

- **Glasses sound in earbuds.** With earbuds or headphones as your phone's
  audio output, everything the glasses play, Hi Rokid's voice included, can now
  play in them while the glasses stay quiet. The glasses capture their own sound
  through the command bridge and stream it to the phone over a dedicated
  Bluetooth channel, separate from Nexus's other traffic. They get their speaker
  back within seconds whenever the earbuds disconnect, the switch is turned off,
  the phone or the Bluetooth link goes away, or either hub stops. Expect about a
  quarter of a second of delay, plus your earbuds' own Bluetooth latency.
- **Favourites on the home.** Up to four applications you pin on the phone sit
  right under your activity cards, above Notifications and Applications. One tap
  opens each one exactly as Applications would. The glasses keep the list across
  restarts; a pinned app that is no longer installed is simply not shown.
- **Conversations scroll as one column.** A conversation reads from top to
  bottom without paging, so long messages and pictures no longer leave gaps.
- **Plugin buttons in the composer.** A conversation can add its own buttons
  next to Dictate and Type, such as **Photo**, and messages can show a picture
  thumbnail in their bubble.
- **Full-page pictures.** A plugin can show a picture on a page with ordinary
  actions under it, such as Send, Retake and Cancel for a photo you just took.
- **Icons on list rows**, such as each service's logo in Meta Messages.
- An application made only of pages opens from Applications without an
  **Open app** row it has no use for.
- A page that changes kind, such as a photo flow going from "Taking photo…" to
  its preview, no longer shows a leftover "removed" row, and a page that
  replaces itself after a tap no longer leaves "Done" in the footer.

### Phone hub

- **Glasses sound in earbuds** in Settings, under Voice; it is off by default.
  The phone shows "Glasses hub too old" until the glasses are updated too, and
  the glasses refresh their command bridge on their own after the update.
- **Favourites** in Settings, under Display: pin up to four applications (plugins,
  the camera or apps installed on the glasses), reorder them and unpin them. The
  list follows the glasses as soon as they connect.

### SDK 0.25.0

- **Composer tools (launcher bundle v5).** A conversation page can put its own
  buttons in the hub composer's bar (a **Photo** button, for instance), hide or
  rename Dictate and Type, and order the bar. A tool runs one of the page's
  actions or opens the plugin's immersion with the page, thread and tool it came
  from, delivered on `/system/plugin/open` as `type: composer_tool` with a
  `context`. Send stays the hub's and keeps every safety rule. Messages may carry
  a thumbnail drawn in the bubble (at most 4 per page, 160 px and 12 KiB each,
  32 KiB together). Older peers see the default bar and text-only bubbles. SDK:
  `supportsComposerTools()`, `ComposerTool`, `ComposerSlot`,
  `ConversationMessage.image`, `onNexusOpen(openType, context)`, and the `camera`
  glyph.
- **Image pages (launcher bundle v6).** `PageBody.Image` carries one bounded
  JPEG or MONO1 preview (512 px per edge, 36 KiB before base64), an optional
  caption and ordinary page actions. `supportsImagePages()` checks the pair.
  Older peers receive a summary without pixels or photo actions. A
  camera-granted page-only provider can use `nexusSnapshotSession` without an
  immersion.
- **Row icons (launcher bundle v7).** A page row may carry a small `mono1` icon
  (`supportsRowIcons()`); older pairs draw the row without it. A plugin that
  declares `LAUNCHABLE=false` and provides pages is listed in Applications as
  pages only, with no **Open app**.
- **Launcher favourites (launcher bundle v8)** are a hub-to-hub setting; plugins
  have nothing to do and cannot read or change them.
- **Card immersions are deprecated.** SDK warnings direct `NexusCard`, card row
  models, `showCard`/`updateCard`, `NexusImage` and `showImage`/`updateImage` to
  launcher pages. Existing plugins remain compatible. Notices, pins, activities,
  Ink, editable notice fields and audio/speech sessions remain supported.

## 2.0.4

- **A clean Relay notification list.** Answered or removed Relay notifications
  leave Notifications instead of piling up as “REMOVED”. An open conversation
  stays available for consecutive replies until you leave its screen.
- Keep expired and purged notification cards harmless without disturbing the
  launcher's navigation or the notification history of other plugins.

Install **Relay 1.4.2 and the glasses hub 2.0.4** for the complete reply fix,
including filtering your own reply echoes before display and read-aloud. The
phone APK is also versioned 2.0.4; phone hubs 2.0.0 to 2.0.3 remain compatible.
Plugins and SDK requirements are unchanged.

## 2.0.3

- **The R08 ring after leaving a plugin.** The ring works again as soon as you
  leave a plugin opened from the new launcher. It could stay dead for up to
  10 seconds after going back, for example from Relay's inbox
  ([#76](https://github.com/Anezium/Rokid-Nexus/issues/76)).

Install the **glasses hub 2.0.3** to receive this change. R08 Access Bridge
needs no update. The phone APK is also versioned 2.0.3; phone hubs 2.0.0 to
2.0.2 remain compatible. Plugins and SDK requirements are unchanged.

## 2.0.2

- **R08 ring launcher action.** R08 Access Bridge's **Nexus launcher** action
  opens and closes the launcher again. It had stopped doing anything on the new
  launcher in 2.0 ([#76](https://github.com/Anezium/Rokid-Nexus/issues/76)).
- **The ring on the Launcher page.** Ring swipes move the selection, one tap
  opens the plugin and two taps go back. Before, only going back worked. A triple
  tap on this page now does nothing.
- **Launching the Nexus app opens the new launcher** once setup is complete. The
  old Launcher page now appears with the Classic launcher, or when the new
  launcher cannot open or a permission prompt is waiting.

Install the **glasses hub 2.0.2** to receive these changes. R08 Access Bridge
needs no update. The phone APK is also versioned 2.0.2; phone hubs 2.0.0 and
2.0.1 remain compatible. Plugins and SDK requirements are unchanged.

## 2.0.1

- **Phone battery badge recovery.** The glasses retry reading Rokid's status
  row after screen transitions, including leaving Prompter and waking the
  glasses, so a temporarily unreadable row can recover without waiting for the
  phone battery percentage to change. Busy launcher screens no longer keep
  postponing a pending refresh. Recovery retries are bounded, and the badge
  continues to use the current row position.
- Add diagnostics when the badge's status-row reading changes, to help
  investigate device-specific display failures.

Install the **glasses hub 2.0.1** to receive this fix. The phone APK is also
versioned 2.0.1; phone hub 2.0.0 remains compatible. Plugins and SDK requirements
are unchanged. This patch does not change News or the stock music bar's overlap
with the battery badge.

## 2.0.0

Update both Nexus hubs together. Relay 1.4.0, Navigation 0.3.0, Media Deck 1.0.4 and Sample 1.0.6 ship alongside and keep working as before with older hubs. Plugin developers get SDK 0.24.0.

### Glasses hub

- **A new Nexus launcher.** Triple tap opens a stack: your live activities first (a route, what plays, a to-do list), then the latest notification, **Notifications** and **Applications**. Swipe moves, tap opens, double tap goes back. The stack keeps its order while it is open, so nothing jumps under your finger.
- **An integrated media player.** Media Deck's launcher player shows its cover,
  title, artist and progress, with Previous, Play/Pause and Next. Its activity
  card has quick controls and Open player; one Back leaves the focused player.
  Paused and idle states remain honest, and a paused player can be resumed.
- **Bands on your terms.** Keep an activity in Nexus while its floating band
  expires or stays hidden. Track changes scroll the full title and artist,
  including while paused. Covers use bounded image caching and degrade safely
  to text/controls when only the narrow transport is available.
- A notification removed from the phone leaves the launcher's promoted cards
  immediately, including below an open page, while its entry remains in
  Notifications history. Selection follows the surviving card and never hands
  an old press to its replacement.
- Restarting the glasses no longer reuses command identifiers remembered by the
  phone, fixing Play/Pause commands silently rejected after an update or restart.
- **Pages instead of apps.** An activity or a notification opens its page inside Nexus: a conversation, a player with Previous, Play/Pause and Next, a route with its map, a checklist. **Open app** is still there when you want the plugin's full surface.
- **Tap to act.** A focused activity command, plugin page row or **Open app** runs immediately, without a confirmation screen. A press begun before the target was drawn cannot act; stale, offline and pending actions keep their guards. Conversation **Send** still needs its own fresh tap after the draft is visible.
- **Maps move smoothly.** Between two route updates a few seconds apart, the map and your position glide instead of jumping, and the map turns smoothly with your heading, on the islands, the route page, Whole route and full screen (with Navigation 0.3.0).
- **Long names scroll.** A destination, street or instruction too wide for its line on the island, the launcher card or the route page scrolls to its end instead of stopping at "…", when the plugin sends it whole (Navigation 0.3.0 does).
- With an older phone too, a plugin page action acts only for a press begun after its row was drawn, so an update never runs a different row.
- **Notification history.** The last 30 notifications of the past 24 hours, in memory only. A message opens its exact conversation. A notification removed from the phone is marked removed and can no longer be answered, and nothing older than 24 hours is shown, even on a launcher left open.
- **Reply from the glasses.** A conversation page offers Dictate (the glasses' microphone) and Type (the phone keyboard). Send needs a fresh tap after you saw it, and the result says the reply was handed to the app, never that it was delivered or read. What you dictated or typed is kept if the link drops or the notification goes away; it is never sent on its own.
- **Navigation on the glasses.** A route shows as text, a minimap, a panel or a full map you can open from its card, with the real streets around a walking route. GPS loss is said plainly and the map turns north-up instead of guessing. A map needs a route Nexus plans itself, such as a walk started from Navigation: guidance read from Google Maps or Citymapper shows as text, and the route's Display choice marks Minimap and Panel unavailable instead of saving a size that changes nothing.
- A one-to-one message no longer repeats its sender before each line, on its card and on the notification band; a group keeps every sender.
- **Newest first.** A newly started activity goes above the ones already running, so a route you start while music plays leads the stack and expands. A track change or a plugin reconnecting does not move anything.
- **Activities over an app.** For each app on the glasses you choose what stays visible while it is in front: your activities, alerts only, or nothing.
- **Whole titles.** What plays reads in full on its card and its island: a title too long for its line scrolls slowly to its end and back while it is on screen. Folded, an activity's island is now its mark beside two lines, the title over the artist, with nothing left empty under them; expanded, its commands are drawn as icons whenever their names would not fit whole, never as "Pre…".
- With an older phone hub, or with the **Classic launcher** chosen, the glasses keep the 1.8 launcher, and activities keep their classic panel and chip instead of the new map islands.

### Phone hub

- **Floating Activities.** Choose Automatic, Always visible, Home screen only,
  On changes, or Activities only per plugin. On changes shows a brief band for
  a real event for 3, 5 or 10 seconds; its retained Activities card is independent.
  Plugins link to these user-owned settings through the SDK.
- Readable Navigation permission guidance, a clear Allow/Manage action and
  retained privacy explanation while Android reconnects its notification listener.

### SDK 0.24.0

- Launcher pages and delivered commands now share the service's existing quiet **Active on your glasses** notification, helping them keep answering while the phone is idle. Pages release it when covered, closed or their lease expires; commands and actions release it after the result (or the existing deadline for an asynchronous command). Existing surface, microphone and ongoing-work holds still compose. Plugins already declaring the session's `specialUse` foreground service need no manifest change; a rejected promotion remains non-fatal.
- The launcher bundle, active only when both hubs negotiate it (`supportsLauncherInteractive()`): page providers and the conversation, media and route page templates; typed page and activity actions with hub-approved quick actions; activity destinations and commands; notice destinations, event keys, conversation events and `withdrawNotice(eventKey)`; `forgetNotices(onAccepted)` asks the glasses to forget every notification the plugin showed, kept by the phone until they do, with `onAccepted` once the phone holds it; route geometry and heading for activities.
- Activity actions are no longer deprecated. On a negotiated launcher they are selectable from the activity's card and page; islands themselves stay passive, and older hubs ignore them as before. Plugins still need a full-surface or notice fallback for hubs without the bundle.
- Launcher taps use `QUICK` when the existing policy and phone stamp allow it, `CONFIRMED` otherwise. The SDK and wire are unchanged; `CONFIRMED` no longer implies a glasses confirmation panel.
- `supportsRenderedMaps`, `renderedMapViews`, `clearRenderedMapDemand()` and `onRenderedMapsChanged()` expose bounded, expiring hub-issued map demand.
- `NexusActivity.headline` (optional, at most 40 printable characters, launcher bundle only) is the longer form of `primary`, such as a whole track title, that the glasses draw on the activity's card and island, scrolled when it does not fit. `primary` keeps its 12 characters and is what older hubs draw; the SDK and the phone drop the headline for them.
- `NexusActivity.wholeSecondary` and `wholeDetail` (optional, at most 120 printable characters a line, launcher bundle only) carry `secondary` and `detail` uncut. The glasses scroll them where the bounded lines would end in an ellipsis; older hubs draw the bounded lines. `NexusGuidanceStep` passes them through.
- `RouteGeometry.anchor` (optional `RouteAnchor(frame, x, y)`, decimetres) places a geometry's frame on the ground so the glasses glide between successive geometries of one `frame` instead of jumping. Older hubs ignore it.
- `RouteGeometry.attribution` (optional, at most 40 printable characters) credits the source of a geometry's `street` and `major` paths. Older hubs ignore it.
- Several model classes gained defaulted parameters. Source calls keep compiling; code built against 0.23.0 must be rebuilt against 0.24.0.

## 1.8.3

Update both Nexus hubs together. The 1.8.2 release published the glasses APK only; this release also ships the phone changes described below under 1.8.2.

### Phone hub

- Recognizes Global Hi Rokid's native scene reports, which contain active names separated by commas rather than JSON. A native prompter was previously read as no scene running, bypassing the assist takeover guard. Scene names are matched exactly; JSON reports remain supported.
- Tapping the "Hi Rokid ended the glasses session" notification reconnects even when the Nexus home screen already exists in the background. Merely returning to Nexus does not automatically reclaim the session, and a stopped hub stays stopped.

### Glasses hub

- Includes the R08 helper restart and shell CPU fixes from 1.8.2, with a matching app version.

## 1.8.2

Update both Nexus hubs together.

### Glasses hub

- After a reboot, the shell watchdog restarts R08 Access Bridge's two helpers when R08 is armed, without reopening ADB port 5555. Before this, R08's ring actions stayed dead after every reboot on glasses running Nexus.
- The watchdog and command bridge no longer risk spinning a CPU core forever when a process they inspect exits at that moment (toybox `tr` loops on that read error).
- When the watchdog declines to restart R08's helpers (package missing or disabled, helper missing, unsafe file owner or mode), it logs the reason once.

### Phone hub

- Map-render reports use live map negotiation directly, avoiding repeated Bluetooth-device discovery while preserving the current-revision checks. Ambient reports no longer wait behind activity or geometry writes; activity publication checks its negotiated support and its live link without discovering Bluetooth devices, so the phone keeps up with the glasses' feedback while a route page is open. Reports for geometry whose write has not succeeded are refused; the next draw renewal can acknowledge it after success.
- Request a fresh plugin connection before delivering a launcher command or page action, and keep it bound until its answer or deadline. Whether this wakes an already-frozen plugin still needs device verification. A refused keep-alive bind still allows a live plugin to answer; losing that connection no longer ends its activity.
- Settings → Glasses display: **Glasses launcher** (Default, New launcher, Classic launcher), the Navigation display size, and per-app behaviour over native apps.
- Plugin access: **Show its activity on the glasses** and **Pin its activity**. The per-plugin one-tap switches are removed; retained quick-action approvals and wire validation are unchanged.
- Plugin access: **Float over the glasses** turns a plugin's island and pin off on the glasses' home and over apps, while its card, pages and notifications stay; on by default, it needs the new launcher (the switch says so), and up to 64 plugins can be kept off.
- **Type your reply.** When you choose Type on the glasses, the phone shows its keyboard, or a notification that opens it.
- A plugin that is revoked, disabled, uninstalled or re-signed leaves the glasses' notification history, even if the glasses were away at the time.
- Route maps report only what the glasses actually drew, under a short owner-scoped lease. Both hubs negotiate this feedback and in-map attribution together; Navigation keeps route-only guidance with an older peer.
- Builds against CXR-L client 1.1.2 through CxrGlobal 0.3.0, and tells Hi Rokid which client version it speaks.
- If Hi Rokid ends the glasses session itself, the hub now reports the link down right away instead of believing it is still up, and the status notification says "Hi Rokid ended the glasses session; tap to reconnect". It does not reconnect on its own.
- The assist button is left to Rokid while Hi Rokid reports a native scene such as a call, a recording, navigation, a payment, translation, an update or the camera on the glasses, so a press over that scene no longer triggers the takeover and its exit burst; a scene reported in the middle of a takeover stops the remaining exit shots. Only explicit reports count; anything Nexus cannot read keeps the button with Nexus as before.

## 1.8.1

Update both Nexus hubs together. This release adds speech-language settings for the phone; it does not publish an Assistant or Media Deck plugin update.

### Phone hub

- **Independent speech language.** Settings → Voice can choose a language separately from the phone UI and speech recognition. Follow phone language remains the default. The selection applies to spoken Assistant replies and previews; an explicit language requested by a plugin still takes precedence.
- **Russian speech.** Russian is now selectable for cloud transcription, and Voice has a Russian preview. Android recognition keeps using its engine's language settings; automatic language detection depends on that engine.
- Voice choices show their locale and engine identifier, whether they need the network, and when voice data needs downloading in Android text-to-speech settings. Regional voices in the selected language are included.
- Missing speech-engine readiness and missing voice data have separate messages. Changing speech language clears an incompatible saved voice.

Full Russian UI translation, a separate cloud TTS provider, and local media voice commands remain follow-up work (#56, #57).

## 1.8.0

Update both Nexus hubs together. Relay 1.3.0 ships alongside; it does not need this hub update.

### Phone hub

- **Glasses files.** A new screen browses the glasses' storage. You can send files from the phone into any folder, copy files from the glasses to the phone (`Download/Nexus/`), create folders and delete. A file that is already on the glasses with the same name and size is not sent again, and a name clash becomes `name (1).ext` instead of overwriting. Every copy is checked end to end with SHA-256.
- **Transfers use Wi-Fi when they can.** When the phone and glasses share a Wi-Fi network, files move over it at up to ~30 MB/s. When they don't, the phone opens a private hotspot and the glasses join it for the transfer. Otherwise files go over Bluetooth at about 180 KB/s. If Wi-Fi drops during a transfer, it finishes over Bluetooth from where it stopped. Transfers keep running in the background with a progress notification, and a stopped transfer offers Retry.
- The phone asks for the nearby Wi-Fi devices permission the first time it needs the hotspot.

### Glasses hub

- Serves the file explorer and keeps uploads safe. A file is written to a staging copy, checked, then published without ever overwriting an existing file. An interrupted transfer leaves nothing behind.
- Full storage access is granted automatically by the helper. If it is missing, **Allow full access** opens the right settings screen.
- The Wi-Fi network the glasses join for a transfer is forgotten afterwards, even after a hub crash, and Wi-Fi returns to the state it was in. The camera keeps priority: opening it releases the transfer hotspot at once.
- The helper updates itself to `2026-10-21.7` after the install.

## 1.7.1

Update both Nexus hubs together. Glasses whose helper died after a reinstall can now be brought back from the phone, without a computer (#53).

### Phone hub

- **Re-pair glasses** in Settings → Maintenance, reachable after onboarding and without Developer mode. It has the glasses pair themselves again; the glasses drive their own Settings, nobody navigates by hand. Leaving the screen ends only the pairing it started. With an older glasses hub it asks for a glasses update instead of claiming success.
- **Repair now** tells you what it found: repaired, nothing to repair, partly repaired, the glasses are pairing again, or the glasses could not be reached over Wi-Fi. A missing record no longer reads as healthy. Failure texts point at Re-pair glasses instead of a setup flow the app hides once setup is done.
- Setup no longer stops at "Your glasses are set up" with only Cancel when the glasses lost their own pairing.

### Glasses hub

- A repair or re-pair always asks the glasses to pair themselves again when they need to, logs the outcome, and can be retried. A failed attempt no longer silences every later one until the hub restarts.
- Background re-pairing respects the Auto-repair switch and is limited to six attempts per run.
- The display stays on while the glasses drive Settings, so the 5-second screen timeout no longer stalls the run; it is released as soon as the run ends, and pressing the power button leaves the glasses asleep.
- A repair that starts with Wi-Fi off waits until the glasses are reachable, checks the helper, and turns Wi-Fi back off. If another app or session needs Wi-Fi by then, it is left on.
- Arming from the phone alone brings the helper back until the next restart and no longer marks the glasses as paired, so the next repair can finish the job.

## 1.7.0

Update both Nexus hubs together and install Patcher 1.1.0 for the integrated YouTube and Reddit guides. Reddit remains Preview: physical R08 and real Reddit writes have not been validated. This app release does not publish an Assistant update.

Plugins that publish no skill catalog keep working unchanged, and a plugin built with the new SDK keeps working on older hubs: every skills call reports the hub as not supporting skills instead of sending.

### Phone hub

- Move the complete YouTube/MicroG tutorial and the Reddit tutorial into Patcher's app entries. Glasses apps keeps the installed-app inventory and opening actions, without duplicate setup cards. Keep the handoff caller authenticated and both tutorials private.
- Add official Reddit 2026.14.0 complete-APKM verification, native installation inventory and the existing explicit auto-keyboard preference for Reddit search and replies. Credentials stay in Reddit.
- **Skills.** A plugin can publish typed operations in a catalog the hub reads
  without starting it; an approved caller, Assistant first, invokes them
  through the hub. The hub stamps both identities, validates arguments and
  results against a bounded schema, hands out opaque expiring references
  instead of the provider's identifiers, reuses the outcome of an exact
  duplicate, refuses excess work as busy, and ends every call within 15
  seconds. A provider is bound for the call only, never opened, and cannot
  draw, notify, or listen on the strength of it. Revocation, package changes,
  and a caller or provider going away end calls, and late answers are
  dropped. The bus inspector shows each outcome without its content.
- **Per-operation consent.** A provider's Plugin access screen lists its
  operations with one switch per operation and assistant, all off, under a
  note that results may reach the assistant's AI provider. A changed
  operation needs approving again; an invalid catalog shows why instead of
  failing the plugin.
- New grants `skills_provider` and `skills_client`, requested through their
  own metadata keys so older hubs keep loading those plugins. Requesting one
  returns an installed plugin to Pending for approval.

### Plugin SDK

- Skills for providers (`onNexusSkillInvoked`, `NexusSkillInvocation`) and
  callers (`requestSkillCatalog`, `invokeSkill`, `cancelSkill`,
  `closeSkillSession`), gated on `supportsSkills`.
- `NexusGuidancePlanner`, `NexusGuidanceStep`, and `NexusGuidanceGlyphs`: the
  guidance-to-activity planner Navigation used, now shared.
- `holdNexusOngoingWork` / `releaseNexusOngoingWork` for an ongoing process
  the wearer started, such as journey guidance.

### Glasses hub

- Preserve the launcher session stack and shared input arbiter, so Back returns through logical stops without trapping users in an app or reopening a dismissed overlay.
- Keep native Reddit opening and inventory alongside YouTube, with the existing trusted hub-to-hub remote input path.

## 1.6.0

Install both Nexus hubs 1.6.0 and Patcher 1.0.0 for guided YouTube setup.

- Open native Android apps from the glasses launcher, with cached app icons.
- Guide MicroG installation, stock YouTube download, on-phone patching, and Google
  sign-in through Keyboard & remote. Nexus never reads Google accounts or tokens.
- Opening YouTube or MicroG restores the glasses' Wi-Fi radio when needed.
  Automatic phone-keyboard opening for YouTube remains an explicit preference.

- Use the target-aware Patcher plugin for YouTube setup, keeping signer-bound approval,
  result-byte validation, same-signer CXR updates and confirmed-install records.
- Patcher replaces the unpublished YouTube Patcher package and generates a new key;
  existing output needs an imported backup or an explicit manual reinstall on glasses.
- YouTube setup says what to expect from Patcher: about 6–7 minutes, kept going in a
  small window while you use other apps, then checked and installed by Nexus. When a
  patched APK is waiting, step 3 leads with Install on glasses and says whether the
  glasses still need connecting.
- Returning to setup while a patch is pending offers **Open Patcher** to check
  progress or use the saved result, without claiming the patch has stopped.
- Ready notifications carry the completed job to the existing Patcher window,
  including after activity recreation, so its authenticated result reaches Nexus.

## 1.5.0

### Upgrade together

Install **both Nexus hubs 1.5.0**, then update Assistant to **1.4.8**.
**Navigation 0.1.0** is new: it keeps the route Google Maps or Citymapper is
guiding you on as one activity on the glasses, and needs both hubs 1.5.0.
SDK **0.21.0** adds activity extras and `registrationGeneration`; plugin API
version 3 and grants are unchanged, and a plugin on an older SDK keeps
working as it did.

### Glasses hub

- **Type over what you were looking at.** A field typed inside its plugin's
  band (Relay's and Assistant's *Type*) now leaves the app behind it in view
  instead of a black screen. The surface holding the real field draws nothing
  of its own and runs in its own translucent task, so neither it nor the Nexus
  window behind it covers the display.
- **A card can wait under its band.** A card with a title and nothing else
  draws nothing while its own plugin's band is up, so a plugin can keep its
  session open without covering the screen; Assistant 1.4.8 does this after
  the assist button. It comes back as a card if the band goes and the plugin
  does not hide it.
- **No more grey veil.** A focused surface no longer gets Android's default
  focus highlight, which washed a light grey over everything a see-through
  surface left in view.
- **Ink tiles that fit.** A figure tile stretched across a column is measured
  at the column's width, so its label and value are no longer cut; a grid row
  takes the height its content needs instead of squashing the row below it.

### Activities

- **The expanded panel fits its value instead of cutting it.** A 12-character
  primary such as "Depart 3 min" used to render as three letters next to an ETA.
  The panel now shrinks it, and moves the ETA to the second row when it still
  does not fit. Every plugin that already uses activities benefits without an
  update.
- **Activity extras, for plugins on the new SDK.** A `badge` draws a line number
  such as "38" as an outlined plate in the glyph's place; a `measure` puts a
  second quantity with the value ("3 min - 250 m" expanded, "250 m" under
  "3 min" beside the glyph in the chip, the street still below); a `track`
  draws stops or stages as a row of dots instead of the progress bar; an
  `urgent` significant update gives the flare a bright outline that beats once,
  at most once a minute per activity, so "get off at the next stop" cannot be
  swallowed by the flare just before it. Nothing is estimated on the glasses:
  every value is the plugin's last report.
- **Activities move as one shape.** The chip, the expanded panel and the flare
  are now one outline that springs from form to form, with the content
  revealed inside it, instead of boxes that swap or fade across each other.
  An activity also grows in when it starts and folds away when it ends.
- **Transit glyphs:** `bus`, `tram`, `train`, `metro`.
- **Mixed versions keep working.** Extras are announced separately from the
  activity protocol version, which stays 1. With an older hub on either side,
  activities keep working and simply show without extras.

### Plugin SDK 0.21.0

- Add optional `NexusActivity.badge`, `measure` and `track`, and
  `updateActivity(..., urgent = true)` for a significant update, with
  `supportsActivityExtras` to tell whether both hubs draw them. Without it the
  activity is still sent and shows without its extras, so no fallback path is
  needed.
- Add `registrationGeneration`. `onRegistrationState(APPROVED)` is reported
  twice for every registration, so it cannot tell a reconnect on its own; a
  plugin that keeps an activity running compares this number with the one
  current when the activity started, and starts it again when it changed.

## 1.4.14

### Upgrade together

Install **both Nexus hubs 1.4.14**. Plugins, the SDK (0.20.0) and grants are
unchanged.

### Phone and glasses hubs

- **The glasses keep the Nexus keyboard.** Keyboard & remote only reaches a
  glasses field through Nexus's own glasses keyboard, and the Hi Rokid app can
  select Rokid's again at any time. The glasses now take it back at boot and
  whenever Rokid's replaces it, while *Keep Nexus keyboard on glasses* is on
  (the default); turn it off in Keyboard & remote to type through Hi Rokid
  instead. A keyboard you installed and chose yourself is never replaced, and
  after three takebacks in ten minutes the glasses stop fighting over it.
- **Use Nexus keyboard on glasses.** When another keyboard is selected anyway,
  Keyboard & remote says so and switches it in one tap. If the glasses hub lost
  the permission to change it, the screen points to the glasses setup instead.
  Both need both hubs.

## 1.4.13

### Upgrade together

Install **both Nexus hubs 1.4.13**, then update Relay to **1.2.4**. Typing a
reply inside the notice needs the new glasses hub; the phone keyboard opening by
itself needs both. On older hubs Relay keeps working: Type opens the separate
field as before. SDK **0.20.0** adds one optional field; plugin API version 3
and grants are unchanged.

### Phone and glasses hubs

- **Type a reply inside the notice.** An editable field can ask to be drawn in
  its own plugin's notice band. The band shows the text and a caret live under
  the message, like an inline reply on an Android notification, and drops its
  action row while the field is open. The band still never takes focus: the
  real field stays on the glasses' surface activity, drawn black, and the band
  draws a local copy of it. Nothing typed crosses the bus before the single
  commit, as with any editable field.
- **The phone keyboard comes to you.** When a plugin opens a text field on the
  glasses, the phone brings Keyboard & remote forward with its keyboard up: on
  its own when Nexus may display over other apps (an *Allow* row on that screen
  asks once), otherwise through a notification to tap. It closes once the field
  is done and returns to the app you were in, and keeps the glasses pointer
  hidden until you touch the pad. Fields you merely land on in other glasses
  apps never trigger it. It needs the Nexus keyboard to be the glasses' input
  method.
- **A `keyboard` glyph** joins the shared answering set, for chips that switch
  a reply to typing.
- **The glasses' `SPP TX` diagnostics are back.** Log the path and id of every
  authenticated frame the glasses send, and the exception class when a send
  fails, without the exception message. This matches the phone side and the
  pre-1.4.12 format.

### Plugin SDK 0.20.0

- Add optional `EditableSurfaceField.inNotice`. It asks the glasses to draw the
  field inside the plugin's own visible notice band instead of as a card. It
  applies only while that band is up; otherwise, and on a glasses hub older
  than 1.4.13, the card renders as before, so no fallback path is needed.

## 1.4.12

### Upgrade together

Install **both Nexus hubs 1.4.12**. The SPP transport now authenticates both
ends, so a 1.4.12 hub refuses an older peer: with mixed versions, media sync,
Wireless ADB traffic, and every other binary or large message stay off until
the second hub is updated. Update the phone app first, then the glasses app
from the phone as usual; the glasses update does not depend on SPP. Plugin API
version 3, grants, and SDK 0.19.0 are unchanged.

### Phone and glasses hubs

- **SPP connections now require mutual authentication.** The phone enrolls a
  pairing key only through the current authorized Hi Rokid CXR session; both hubs
  protect it with Android Keystore. Every SPP connection proves possession of that key,
  and every frame carries a directional MAC and replay counter. Unauthenticated
  clients cannot send commands or replace an active connection's output.
- **Upgrade both hubs for the SPP data plane.** Legacy SPP peers are rejected;
  the existing CXR control path remains available. Binary and large messages,
  including media sync and Wireless ADB data-plane traffic, require authenticated
  SPP and return `NO_DATA_PLANE` until the first key delivery and authentication.
  Plugin API and grants are unchanged.
- **Pairing follows the current Hi Rokid-authorized CXR session.** Keys are scoped
  by CXR serial number, then device name, then a single current-session fallback.
  Every CXR reconnect reoffers the key, including after a glasses reset. Successful
  SPP authentication records the Bluetooth-address-to-CXR-identity binding for
  offline reconnects; otherwise the last identity is used. With several glasses,
  the key follows the currently CXR-connected pair. A mismatched key retries with
  normal backoff without deleting or regenerating the stored key. An unreadable
  phone key can recover through a ready authorized CXR session: persist a
  replacement before reoffering it. Offline attempts remain fail-closed, and
  repeated storage failures reuse one replacement. The existing connection
  notification shows recovery progress or unavailable pairing state.
- **A ready CXR identity wakes SPP reconnect immediately.** Reset the reconnect
  backoff without starting another connection loop or interrupting a live session.
- **SPP pairing and traffic diagnostics retain no key material.** Log key offers
  on the phone and successful installation or replacement on the glasses. Restore
  the glasses' authenticated `SPP RX` metadata and the phone's `SPP TX failed`
  exception class without logging exception messages or provisioning payloads.
- **Pending SPP handshakes no longer exclude a bonded reconnecting phone.**
  A complete Hello is required within one second, and a bonded candidate can
  replace an unbonded pending candidate. Slow dispatch callbacks no longer hold
  the connection-state lock; key installation runs off the main thread.

## 1.4.11

### Upgrade together

Install **both Nexus hubs 1.4.11** before using notices, then update Relay to
**1.2.3**. Notice protocol v5 requires matching phone and glasses hubs; mixed
hub versions are not supported for notices. Plugins need to be rebuilt with
SDK **0.19.0** to gain the new callback protection. Plugin API version 3 and
existing grants are unchanged.

### Phone and glasses hubs

- **An SPP interruption no longer disables a live notice's SDK callbacks.**
  Losing or restoring one glasses transport leaves the current question intact;
  an explicit hide, replacement, or fresh registration still protects against
  stale replies. A newer owner hide also clears an older visible band when a
  replacement show was lost or failed image decoding.
- **HUD routing has dedicated owners.** The phone hub delegates notices, pins,
  activities, ordinary surfaces, and Ink to separate routers, with regression
  tests for owner delivery, reconnect state, and closure. Surface detach still
  preserves an active microphone lease through the existing audio lifecycle.
- **Notice replies stay with the question the wearer saw.** Both hubs now bind
  actions, gestures, and dismissals to the notice instance and question, so a
  delayed event cannot act on a replacement from the same plugin. The SDK also
  filters stale callbacks already queued for a plugin. Notice protocol v5
  requires matching phone and glasses hubs; rebuild plugins with the updated
  SDK to gain the callback protection.
- **A failed notice reply is visible.** The glasses show *Delivery not confirmed*
  when the transport rejects a send, retaining the one-answer guard instead of
  risking a duplicate effect after a partial write.
- **An interactive notice keeps key priority over focused Nexus windows.**
  Direction, confirm, and Back now reach the notice before the launcher or
  surface beneath it, including local activity and overlay windows. Confirming
  a notice can no longer activate an underlying control through those paths.
  The same dispatcher handles accessibility input and paired directional keys.
- **Relay countdowns keep the same question.** The SDK's optional `rearm = false`
  update refreshes action labels without invalidating a tap in flight.
- **Directional input can select Ink actions.** Tappable controls now have an
  outlined selection tracked by their node id. Confirm activates the selected
  control, and updates retain that selection when the node still exists. Paired
  directional key reports count as one move. A notice can take input above the
  page and return to the same selected Ink control when dismissed.

### Plugin SDK 0.19.0

- Add optional `NexusNoticeUpdate.rearm`. With `rearm = false`, a label-only
  action update preserves the current question, selection, and one-answer
  guard. This requires `noticeInteractionVersion: 1`; an older phone hub returns
  `CAPABILITY_NOT_AVAILABLE` rather than silently changing the question.
- Filter queued notice callbacks by the current local question. An SPP-only
  interruption does not retire that context, and reconnecting does not undo an
  explicit hide.
- **Callback contract change:** `onNoticeClosed` belongs to the current local
  notice context, not to every `showNotice` call. An immediate hide followed by
  show may suppress the previous `closed(owner)` callback. Plugins must not
  depend on exactly one close callback per show to clean up replaced state.

Validation and remaining transport-recovery follow-ups are recorded in the
[review and device retest](docs/reviews/hud-interaction-review-follow-up.md).

## 1.4.10

### Phone hub

- **Microphone plugins can let the glasses sleep without stopping.** A plugin
  that explicitly detaches its last surface while holding the active audio
  lease now stays bound in a visible, revocable background state. The launcher
  remains free, reopening resumes the plugin, and releasing, revoking, or
  stopping the lease always final-closes it. The phone plugin row shows
  *Listening in the background* with a **Stop** action. Requested in #37.
- **A compact microphone indicator that cannot stay stuck after a crash.**
  Sample 1.0.3 shows `MIC ON` / `Stop on phone` and renews a five-second pin
  only while audio frames arrive. Normal stops hide it immediately.

### Plugin SDK 0.18.0

- Add `NexusSurfaceSession.detach()` / `hide(detach = true)`,
  `PluginCloseTypes.BACKGROUND`, `PluginOpenTypes.RESUME`, and the default
  `onBackground()` / `onNexusBackground()` callbacks. A background close keeps
  only the active audio session and its foreground service; resume is delivered
  as a fresh open, while every final or unknown close retains fail-closed
  behavior.

## 1.4.9

- **Speech patience is now your choice.** Settings > Speech gains a Patience row
  that controls how long the glasses wait for you to start speaking, and how long
  a pause can last before your sentence is considered finished. The built-in
  Android recognizer no longer gives up after three seconds of silence either:
  it is only started once you begin speaking, so your patience is the only
  clock that counts.

## 1.4.8

- **Rokid's assistant on the button, Nexus in the launcher.** Under *Replace
  the glasses assistant* on a plugin's permissions screen there is now a second
  switch, *Assist button opens Nexus*. Turn it off and the assist button goes
  back to Rokid's assistant while the plugin stays in the glasses launcher, one
  pick away; it never touches the permission itself. Assistant can flip the same
  switch from the glasses. Asked for in #35.
- **Plugins learn why they were opened.** The SDK now passes the hub's reason
  to `onNexusOpen(openType)`: a launcher pick, the assist button, or a
  re-adoption after a restart. Existing plugins keep working unchanged.
- **A status row on every Nexus surface.** Phone charge, the date and the
  glasses' own charge now sit at the bottom of every plugin surface on the
  glasses, and a typed field starts clean when its card is reopened. Thanks to
  ruruw.

## 1.4.7

- **Four ways the glasses could get stuck are gone.** A full review of the
  glasses app found paths where one bad moment left it wedged until a restart:
  a phone that dropped off Wi-Fi mid-session could block every later camera
  reconnect; a *Repair now* sent while setup was still finishing could wait
  forever, and every repair after it answered "busy"; the boot-time start could
  overrun the window Android gives it; and one hiccup in the periodic capture
  check silently switched that check off for good. Each is now bounded or
  logged and carried on, and an expired pairing window that cannot be closed
  gives up after a few tries instead of retrying every five seconds forever.
  The camera, repair and boot paths were verified on hardware.
- **Every release is tested before it is built.** The unit tests for both hubs
  and every plugin now run on each push and pull request, and a release that
  fails them is not published.

## 1.4.6

- **A plugin can now ask you to type.** A card on the glasses can carry one
  text field. It works with a keyboard paired to the glasses, and with Nexus's
  own Keyboard & remote screen on the phone: what you type lands in the field
  as you type it, Enter submits. Relay uses it for typed replies and Assistant
  for typed notes. Thanks to ruruw, who built it and tested it on hardware.
- **The Nexus launcher no longer reappears behind a closed card.** After a
  plugin's full-screen card closed, Android sometimes brought back the Nexus
  launcher screen it had left paused underneath, instead of what you were
  looking at before. It now closes itself once it is only a leftover.
- **Settings can check the glasses' accessibility services.** A new *Check
  accessibility services* action under Maintenance asks the glasses which
  services besides Nexus's own are enabled: a foreign one sitting in front of
  Nexus's key handling has turned out to be the cause behind several "input
  stopped working" reports. It also says so when Nexus's own service is off.
- **Hub errors now reach plugins.** An error the hub sent back for a plugin's
  request never carried the plugin's id, so the plugin's SDK dropped it before
  the plugin saw it. A plugin is now told, for instance, when another plugin
  holds the foreground surface it asked for.

## 1.4.5

- **The update button now says why it can't.** Pressing Install or Reinstall on
  the glasses-app banner while the glasses were out of reach did nothing at
  all — no progress, no error, just a button that ignored you. The press now
  answers with the actual problem on the banner itself: the glasses aren't
  connected, reconnect them first. Thanks to cep b for the report.

## 1.4.4

- **Setup now asks for the one switch it cannot see.** The Hi Rokid app has an
  ADB debugging switch in its developer section. With it off, the glasses still
  pair and still report developer options as available, while every command
  setup needs is refused — so setup stopped halfway with nothing naming the
  cause, and it read as though the phone were unsupported. It never was.
  Onboarding now asks for that switch before automatic setup and opens Hi Rokid
  for you, manual setup says it before its checks rather than after they all
  pass, and the developer-options error points at Hi Rokid instead of at the
  step that had just failed. Thanks to MayonezSlap, Shon-z and JFernandes2612,
  who found it and posted the workaround before we knew what it was.

## 1.4.3

- **A document opens where reading begins.** A reader page always opened on its
  last paragraph. That is right for a conversation, where the newest line is
  the one you want, and wrong for an article: plugins showing a piece of prose
  dropped you at the closing note, and you scrolled up to find the start. A
  plugin can now say a page is a document rather than a stream. Those pages
  open at the top, and an update leaves you where you were reading instead of
  pulling you to the new end. Conversations behave exactly as before. Thanks to
  beyondlevi for the report and the diagnosis.

## 1.4.2

- **Your phone is now a trackpad for the glasses.** Drag on the pad and the
  glasses' own pointer moves with your finger; tap to click, hold to
  long-press. It drives the pointer the system already has rather than drawing
  one of ours, so it behaves the same everywhere — the Rokid launcher, a
  third-party app, anything on the lens. If the control link drops, Nexus falls
  back to its own cursor rather than leaving you stranded.
- **The remote has a real directional cross.** Up, down, left and right where a
  thumb expects them, select in the middle, back on its own line. The glasses
  move focus in the direction you pressed, and fall back to the next or
  previous item when a screen has nothing that way, so a press is never
  silently ignored. The pad and the cross sit side by side: use whichever fits
  the screen you are on.
- **The keyboard stops opening on its own.** Every time the glasses focused a
  text field, the phone raised the keyboard — so walking through a screen full
  of fields reopened it under your thumb at every step. It now opens when you
  tap the field.
- **Navigating wakes the display.** A direction press means someone is holding
  the phone and driving, so the glasses light the panel back up instead of
  moving through a screen you cannot see.

## 1.4.1

- **Assistant can act on the phone calendar.** It can add and list events after
  the wearer grants Android calendar access, and deletion fails closed unless
  exactly one event matches the requested title and start time. Recurring
  series require an explicit whole-series request.
- **Ink pages are a public HUD surface.** Plugins with the separate
  `ink_surface` grant can submit a strict, inert subset of Rokid's `.ink`
  format through the typed SDK, patch its data without resending the page, and
  receive ready, action, close, and typed validation-error callbacks. The phone
  compiles the page into bounded revisioned documents; the glasses render it
  with native Views, charts, inline Lottie, progress, and declarative canvas —
  no WebView, JavaScript, URL loading, or page-side network access. Assistant
  uses the same path for generated pages and template-driven results.
- **The phone can control native glasses apps.** The new Glasses apps screen
  lists and opens launchable APKs already installed on the glasses. Keyboard &
  remote adds previous/next/select/back navigation plus an ephemeral phone
  keyboard for the editor currently focused on the glasses. The hub-to-hub
  protocol is versioned, replay-safe, and unavailable to plugins; sensitive
  fields secure the phone window and existing editor contents are never copied
  back to the phone. Native APK installation is not part of this release.
- **Wireless ADB can be enabled and paired without driving Settings.** The
  new Wireless ADB plugin asks for an explicit privileged capability, trusts
  the current glasses Wi-Fi network through a fixed signed bridge command,
  and creates a two-minute pairing code for a computer on the same LAN. The
  code is never persisted or logged, its screen blocks capture, and expiry
  stays tracked until the pairing service is confirmed closed or the transport
  is disabled fail-closed.
- **Wireless ADB can recover from Wi-Fi being off.** Enable & pair now turns
  the glasses' Wi-Fi radio on and waits for a saved network before enabling
  ADB. Disabling wireless debugging remains deliberately scoped to ADB and
  leaves the normal Wi-Fi connection running.
- **The glasses remote has its buttons back, and both controls can be
  hidden.** Previous, next, select and back were laid out in a way that gave
  them no width at all, so the remote card was empty on every phone, and the
  keyboard card stretched far enough to push that card off the screen. Both
  are fixed, and Settings › Glasses now decides whether Keyboard & remote and
  Glasses apps appear on the home screen.
- **Manual pairing works on networks that block device discovery.** The glasses
  now tell the phone which port to connect to instead of both sides hoping
  mDNS finds the other — that lookup silently returns nothing on routers with
  multicast filtering or client isolation, which left pairing stuck with no
  usable port. Both the phone and the glasses need this release for the new
  path to apply.
- **Assistant answers stay visible through their whole display episode.** A
  single episode owner now spans the listening band, handover, and answer
  surface. Notice windows keep their normal screen-on flag, while the
  Assistant's scoped wake lock covers the band-to-card or band-to-Ink handover
  and is released when that episode ends.
- **Relay keeps delivering after days, even on phones that kill background
  apps.** Some Android systems (ColorOS in particular) quietly kill the
  process that listens for notifications, and Relay went silent until the app
  was opened again — typically a day or two after setup, with every battery
  setting already correct. The hub now holds a guardian binding on the
  listener plugin, so the system restarts it instead of leaving it dead.
- **Relay conversations are readable and live.** Inbox threads open as native
  full-screen reader documents, and a thread already on screen refreshes in
  place when its notification gains a message. Scroll position is preserved,
  while dictation, reply review, and sending remain uninterrupted.

## 1.2.11

- **The update banner says what the update is.** It used to offer a version
  number and nothing else, so anyone who already knows the app had no reason
  to suspect there was anything worth reading behind it. The first lines of
  the release notes now sit in the banner, cut off after three — tap the
  banner for the rest. Install still just installs.

## 1.2.10

- **The Store's Remove button removes again.** The new plugin detail screen
  asked Android to uninstall without holding the permission that request
  needs, and Android declined in silence — the tap did nothing. The app now
  declares it, and Remove opens the system uninstall dialog as intended.

## 1.2.9

- **The Store is twice as dense.** The list is now one slim row per plugin —
  icon, name, author, version or size, and a state mark — so about eleven
  plugins fit on a screen instead of four and a half. A pending update reads
  as an amber "Update" with an amber-edged row, and the header counts the
  catalogue: how many plugins, how many installed, how many updates.
- **Every plugin has a real page now.** Tap a row and everything the old card
  had no room for is there: a full-width install or update button, version,
  size, date and source at a glance, the plugin's What's new with a Read
  more fold, screenshots when the author published some — tap one to see it
  fullscreen and swipe through the rest — the long description, the
  capabilities it asks for, and an uninstall row. A History screen lists
  every release the plugin has ever shipped, with its notes.
- **The app has a changelog too.** Tapping the amber update banner — or
  Settings › About › What's new — opens the app's own release notes: the
  waiting version in full, every earlier release below it, and an install
  button at the bottom that follows the download live.
- Release notes and screenshots were always published by the plugin
  registry; the Store simply never showed them. No plugin needs an update
  to appear correctly.

## 1.2.8

- **A second message no longer arrives on a dark display.** When a short
  notification woke the glasses and expired, the display went back to sleep —
  and for the next few seconds any message that followed was accepted,
  displayed, and never seen, because the screen simply wasn't lit. A new
  message may now wake the display even right on the heels of the previous
  one. It stays polite about it: two wake-ups in a row at most without you
  touching anything, then the glasses wait for a quiet minute — so a runaway
  app still can't keep the screen burning, and the battery work from 1.2.6
  is untouched. Two timing holes went with it: a message landing at the
  exact moment the display was being put to sleep, and one landing during
  the quarter-second where the previous band was still fading out, both of
  which used to leave the new message invisible.

## 1.2.7

- **The built-in speech engine now works on phones whose default recognizer
  isn't Google's.** The Android engine feeds the glasses' microphone straight
  into your phone's speech service — but many phones (Vivo, Samsung…) ship
  with the maker's own service as the default, and those refuse audio that
  doesn't come from the phone's own mic. Nexus used to give up right there
  with a cryptic "client failed". It now walks through the other recognizers
  installed on the phone — Google's, then the on-device one — and uses the
  first that accepts the stream. And on the rare phone with no recognizer
  that can take external audio at all (ROMs without Google services), the
  message now says so plainly and points you to the cloud engines instead.

## 1.2.6

This release is about the battery (thanks for the detailed report!). Three
separate drains were found on the glasses, and all three are fixed.

- **The display goes back to sleep on its own.** The glasses' system never
  turns the display off by itself — and a display left awake costs about a
  quarter of the battery per hour, even when the optic looks black. Anything
  that woke the screen and didn't put it back — a notification, a glance at
  the launcher, a photo — quietly kept that meter running. Nexus now watches
  over it: three quiet minutes on battery — nothing on screen, nothing in
  use — and the display is put back to standby, exactly as if you had done
  the gesture yourself. It also no longer mistakes a full, unplugged battery
  for "still charging", which used to block the first standby after a full
  charge.

- **The command bridge stopped pacing.** The helper that lets the phone reach
  the glasses' system checked for work every single second, around the clock —
  measured at several percent of a CPU core doing nothing. It now sleeps until
  it is actually rung, with the same responsiveness when real work arrives.

- **Wi-Fi that Nexus turns on, Nexus now turns off — always.** Setup and the
  glasses camera sometimes left the radio running forever: a crash or restart
  at the wrong moment erased the note that said "we turned this on". That
  note now survives crashes, one caretaker decides when the radio is truly
  no longer needed, and a standing sweep retries anything a crash
  interrupted. Wi-Fi you enabled yourself is never touched.

## 1.2.5

- **Settings got a spring clean.** The main settings page had slowly collected
  every switch, preview and console in one long scroll. It now reads as short,
  honest sections — Connection, Glasses, Plugins, Maintenance, Advanced — and
  the display controls (screen position with its draggable preview, the phone
  battery chip, expanded activities) moved into their own *Display* screen
  under Glasses, with the row showing at a glance whether the position is
  automatic or manual.

- **The console earned its own screen — and a memory.** It used to sit at the
  bottom of the settings page and only showed what happened while you were
  looking at it. It now lives under Maintenance → *Console*, opens already
  filled with the recent activity that happened before you got there, keeps
  tailing live, and has a Share button so you can send the traces along with
  a bug report.

## 1.2.4

- **The display now follows your screen position.** The Hi Rokid app lets you
  raise or lower the glasses' virtual screen, and Rokid's own interface moves
  with it — but Nexus kept drawing everything at the top of the panel. If you
  keep your screen low, that put the notification window and every other Nexus
  surface out of comfortable view (thanks for the report!). The glasses now
  detect where your screen sits and move everything Nexus draws — notifications,
  assistant answers, plugin displays, the launcher — to meet it. There is
  nothing to set up: adjust the screen in Hi Rokid and Nexus follows along.

- **Prefer to place it yourself?** Settings → *Glasses display position* has a
  switch to turn the automatic following off, and a small mock of the glasses
  screen you can drag to pin the display exactly where you want it.

## 1.2.3

- **Spoken answers always use your phone's voice now.** The glasses' built-in
  voice, which previous releases fell back to whenever the phone's speech had
  no safe place to play, turned out to be the mystery behind several reports:
  it only really speaks English and Chinese, spells anything else out letter
  by letter, and reads numbers strangely enough that an English time was
  heard as "answering in Chinese". That fallback is gone. Every spoken answer
  is synthesized by the phone, with the voice and speed you picked, and plays
  through your glasses or earbuds. When the Bluetooth audio link has dozed
  off, the answer now waits a few seconds for it to wake instead of grabbing
  the nearest bad voice — and if no ear ever becomes available, it stays
  unspoken: the text is on the display either way, and silence beats speech
  you cannot understand. The phone's own speaker still never plays a word.

- **The Output setting is retired.** *Automatic* versus *Glasses only* was a
  choice between two workarounds for that fallback. With the glasses' voice
  out of the picture there is nothing left to choose: the Voice screen now
  simply shows the speed, the voices, and where the sound will go.

## 1.2.2

- **The typed pairing form works again.** On the Manual setup screen, entering
  the glasses' IP address, port and pairing code and pressing Pair used to do
  nothing at all — no error, no progress. The form was only wired up for a
  state the wizard never actually reached, so every attempt was silently
  refused. Typed pairing now starts from wherever the wizard is, and when a
  request genuinely cannot be sent, the screen says so instead of staying
  quiet. It also keeps using the connect port the glasses last reported, so
  pairing no longer depends on network discovery that many routers block.

## 1.2.1

- **Spoken answers stop coming out of the phone.** Since 1.1.6, plugin speech
  has been synthesized by the phone's own voice and carried to the glasses
  over the regular Bluetooth audio link. When that link isn't there — media
  audio disabled for the glasses, or the glasses simply not the phone's
  active audio output — the answer used to play out loud on the phone's
  speaker, with no way to redirect it. Now the hub checks where the sound
  would actually land before speaking: if the only destination is the phone's
  own speaker, the utterance goes to the glasses' built-in voice instead.
  Earbuds keep their priority — if you have some in, answers stay in them.

- **And you can pin speech to the glasses outright.** Settings → Voice gains
  an Output choice: *Automatic* (the behavior above) or *Glasses only*, which
  always uses the glasses' own voice — the one they share with Rokid's
  assistant — and never opens the Bluetooth audio stream. A wearer who picks
  it is never surprised by the phone speaking into the room: with the glasses
  unreachable, an answer fails quietly rather than out loud. It also spares
  you the glasses' music card, which likes to pop up when phone audio starts
  streaming their way.

## 1.2.0

- **A long text makes the notice grow.** The band across the top of the HUD
  used to hold eight lines behind a fixed ceiling, whatever it was asked to
  carry. Now it is sized by what it carries: a short notice stays the familiar
  glance, and a long one grows in place — up to nearly the whole display, with
  pages that deepen to fourteen lines when there is room for them. Reading
  works exactly as before: swipe to turn, a page counter in the corner, and
  the band staying up as long as you keep reading. Notices with answer buttons
  keep their compact shape; choosing does not need a bigger band.

- **The text budget finally matches the band.** A notice may now carry 8,192
  characters — eight times the old ceiling — so a detailed answer or a long
  message ends where it ends, not where the wire used to cut it. This is a
  protocol change (notice v4): the phone and glasses halves of Nexus check
  each other exactly, so update the app and let it bring the glasses along —
  a mismatched pair simply declines the band rather than truncating in
  silence.

- **Assistant answers stop being told to be short.** With the band able to
  hold a real explanation, the Assistant plugin (1.0.1) lets the model answer
  as fully as the question deserves, in real paragraphs. Update the plugin
  from the Store to get the longer answers.

## 1.1.9

- **The glasses repair their own helper after a restart.** The last release
  fixed the folder that had silenced the privileged helper; this one fixes the
  restart that kills it. Every reboot takes the helper down, and reviving it
  needs the glasses' Wi-Fi — which this firmware boots with off. So now, about
  twenty seconds after a restart, when the helper is missing, Settings opens
  briefly on the glasses, turns Wi-Fi on, and gets out of the way. The repair
  itself happens in the background, and once the helper is back the Wi-Fi is
  switched off again through it: the glasses end up exactly as they booted,
  minus the breakage. Measured on hardware, the whole thing takes about
  fifteen seconds — and if no known network is in range, the radio simply
  stays up and the repair completes on its own the first time one is.

- **It runs under your standing consent, once per boot at most.** Nexus →
  Settings → Glasses maintenance holds the switch — *Auto-repair at boot*, on
  by default, remembered by the glasses themselves so it works with the phone
  out of reach — and a *Repair now* button for everything else, which answers
  plainly: repaired, nothing to repair, or could not turn the Wi-Fi on.

- **Syncs stopped paying for a dead helper.** Deleting a capture through a
  helper that was gone used to spend six seconds per file discovering the same
  absence — a twenty-photo sync stalled for two minutes for nothing. The hub
  now knows the helper did not survive the reboot and says so once, instead of
  proving it file by file.

## 1.1.8

- **Deleting a capture from the glasses after it syncs works again, and stays
  working.** The hub and the privileged helper that does what an ordinary app
  cannot talk through a folder on the glasses. If the helper created that
  folder first, it owned it, and the hub could no longer put a single request
  in — so every command through that channel failed, silently and for good:
  removing a synced capture, and turning the glasses' Wi-Fi on without taking
  over your display. Photo Sync said the glasses had refused the delete, which
  was true and useless. The helper no longer creates the folder, clears one
  that is not the hub's, and the hub now checks that the channel it is about to
  use is one it can actually write to.

## 1.1.7

- **Videos from the glasses finally reach your phone.** Photo Sync has always
  promised that a long video resumes across sessions, and that machinery does
  work — but no video ever got far enough to use it. The capture catalog
  scanned only the folder the photos land in, on the belief that videos landed
  beside them. They do not: this firmware keeps them somewhere else entirely.
  So a recording was never listed, never transferred, and tapping *Sync now*
  answered that nothing was waiting while a 47 MB clip sat on the glasses. Both
  folders are watched now.

- **A synced photo keeps the day it was taken.** Captures reached the phone
  gallery with no date of their own, so they sorted by the moment they arrived:
  a day of photos synced at bedtime piled up at bedtime, in the wrong place in
  your timeline. The cause was inside the files. The glasses camera writes one
  EXIF date field and not the one Android actually reads, so the phone now
  fills in the missing field as each capture is published, using the capture
  time the filename already carries. Photos synced before this release keep the
  date they were given.

## 1.1.6

- **Speech comes from your phone now, and it can finally pronounce your
  language.** The last release had the glasses speak with their own engine.
  That engine turned out to know English and Chinese and nothing else: handed a
  French sentence it read the letters out one by one. It was never going to
  learn — the Rokid assistant sounds right in French because it does not use
  that engine either, it streams audio from the phone. So we do the same, with
  the phone's own voice. It reaches the glasses over the Bluetooth audio they
  already carry, which also means it follows your ears: put earbuds in and the
  answer goes there instead. If your phone has no usable voice, the glasses
  engine still takes over.

- **A voice you choose, at a speed you choose.** On the glasses those were
  device-wide settings shared with Rokid's own assistant, so we left them
  alone. On the phone they are ours to set for each sentence, so Settings has a
  Voice screen: pick the speed, pick among your phone's voices, and hear each
  one before you keep it. Voices that need a network say so, because choosing
  one sends what is spoken to be synthesised elsewhere.

- **The answer no longer arrives a second after you read it.** Bluetooth audio
  goes to sleep when nothing is playing, and waking it was being paid at the
  worst possible moment — right when you were waiting to hear the reply.
  Measured on real glasses, that cost 1.6 seconds. The link is now woken when
  the microphone opens, which is when we already know an answer is coming, so
  the wake-up hides behind your question: 6 milliseconds instead of 1600.

- **The assistant speaks its answers, and knows what you have told ChatGPT.**
  Ask it something and you hear the reply as well as see it, which is what a
  thing you talk to should do. It also pulls in the memories and custom
  instructions from the ChatGPT account you signed in with, instead of asking
  you to paste them in by hand, so it starts out already knowing what that
  account knows. Both can be turned off.

- **A notice keeps the input it asked for, and hands the display back when it
  leaves.** A banner that wanted your answer could have its taps taken by
  whatever was underneath, and dismissing one did not always return the glasses
  to standby.

## 1.1.5

- **Plugins can speak.** A plugin could put words on your display and take
  words from your mouth; it could not say anything. `tts` is the missing half:
  a new capability, granted per plugin and revocable like the others, that has
  the glasses read text aloud. The speech is produced on the glasses
  themselves, by the engine the Rokid assistant already uses — nothing is sent
  anywhere, nothing needs a network, and it works exactly as well with the
  phone in your pocket. Voice and speed stay where you already set them, in the
  Rokid assistant's own settings: they are your choice for everything that
  speaks on the device, so no plugin and not even the hub may change them.

- **Speech stops the moment the microphone opens.** Reading and dictating share
  one pair of ears. Left running together, the glasses record their own voice
  into whatever you are trying to say, and the transcript comes back with the
  notification read into it. Any request for the microphone now silences
  whatever is being spoken, and the plugin is told plainly that the platform
  stopped it. Cancelled speech never resumes on its own: by the time the
  microphone closes you have moved on, and a sentence finishing itself behind
  you is worse than one you did not hear.

## 1.1.4

- **Lists follow the selection past the viewport.** A card list rendered every
  row and let the screen clip the rest: with more conversations than the optics
  hold — eight notifications in the Relay inbox was enough — moving the
  selection past the last visible row kept working but showed nothing, on every
  plugin that sends list rows. The glasses now window the list around the
  selection: the selected row is always fully visible with a row of context
  after it when it fits, and muted `▴ 3` / `▾ 12` markers say how many rows
  hide on each side. A list that fits renders exactly as before. Thanks to
  Brilliant-Flight3682 for the report.

- **A notice can black out everything behind it — when you ask it to.** By
  default a notice still lands on top of whatever the wearer is doing, and the
  scene stays visible around it; that superposition is the point of a
  heads-up display. But a notification arriving over standby widgets reads as
  a collage, so the notice protocol gains `backdrop`: an opt-in, show-only
  flag that fades an opaque black scrim in with the band and hides every
  window behind it until the notice leaves. On the additive optics the scrim
  emits nothing — the rest of the display simply goes away. Relay surfaces it
  as "Black out behind notifications", off by default. Thanks to
  Brilliant-Flight3682 for describing the Even G2 experience this borrows
  from.

- **Glasses updates no longer fail on Android 11 phones.** The downloaded
  glasses APK was verified by asking the phone's PackageManager to parse it —
  and Android refuses to parse any archive whose minSdk it does not meet. The
  glasses hub ships with minSdk 31, so an Android 11 phone, the oldest Nexus
  supports, reported every glasses APK as "unreadable" and could never install
  or update the glasses app over the air, while the same APK installed fine
  over a dev cable. The phone now accepts an archive it cannot parse when the
  GitHub release digest has already verified it; phones new enough to parse
  still enforce the package name as before. Thanks to Sofathinker for the
  report and the settings log that pinned it.

## 1.1.3

- **Messages leave the glasses over SPP again.** 1.1.2 sent control traffic over
  CXR first, on the reasoning that it kept small messages out of the queue photo
  sync moves megabytes through. That reasoning still holds; the path no longer
  does. On Hi Rokid Global G1.11.11.0727 the glasses-to-phone CXR direction does
  not arrive: the glasses report `CXR-S TX ... result=0`, the phone's Rokid app
  logs the frame with its full payload and answers RESPONSE_SUCCEED, and the
  bound third-party client is never called. Opening a plugin from the glasses
  did nothing at all on an updated phone.

  Phone-to-glasses over the same link is unaffected, so the ordering is now
  deliberately asymmetric - the two directions no longer have the same
  reliability, and pretending otherwise cost a working feature. Thanks to
  @gtacoder-collab for the report that pinned it to the callback and for holding
  the line when we reverted it in 1.1.2.

- **The CXR receive path says when it drops something.** An unexpected key or an
  undecodable payload used to return in silence, which made "the callback was
  never invoked" and "the callback ran and threw the frame away" impossible to
  tell apart from a log. They have completely different causes; the absence of
  these lines is what proved which one this was.

## 1.1.2

- **Control messages leave the glasses over CXR again**, with SPP as the
  fallback rather than the first choice. 1.1.1 reversed that order to route
  around a CXR link that reported sends it had not delivered. It was the wrong
  trade: SPP is one RFCOMM channel with a single write lock, and it is the
  channel photo sync moves megabytes over, so a control message queued behind a
  chunk waits for that chunk to finish. CXR's separate path and small size
  ceiling are what keep control traffic out of that queue. The SPP fallback was
  already there and is unchanged; what it cannot cover is a send reported as
  successful that never arrived, which needs a real acknowledgement rather than
  a different running order.

## 1.1.1

A fix for something that only ever worked on one desk, found and fixed by
someone it did not work for.

- **The glasses are found by what they are, not by whose they are.** The phone
  hub matched one hard-coded Bluetooth address, written on the first day of the
  project and never generalised because the only tester owned that unit. Any
  other pair was invisible to it. The hub now identifies the glasses by the
  Nexus SPP service they advertise, with the `Glasses_*` name and the
  last-known address as fallbacks for when Android drops the remote metadata
  after a disconnect. Reported and fixed by Alexander Zhilin (#1, #2).
- **Photo Sync can move captures off any pair of glasses.** Outbound binary
  frames are the one path with no CXR fallback, so without a working SPP socket
  a capture could not leave the glasses at all. It could not have worked for
  anyone but us, and now it does.
- **Control messages from the glasses prefer the live SPP socket**, falling
  back to CXR, rather than the other way round.
- **The update banner no longer asks you to reinstall an app that is current.**
  Glasses going quiet used to erase the record of what they were running, so a
  stopped hub or a dropped link turned into "Reinstall latest glasses app" for
  an app that was already up to date. Both version numbers now survive the hub,
  and a hub that has not reported in yet no longer overrides what they prove.

## 1.1.0

The release Relay arrived in: messages on your glasses, answered out loud,
without touching the phone. Plus a first run that no longer needs a computer,
and the platform work both of those needed.

### Messages on your glasses

- A message you can reply to now reaches the glasses as it arrives, lights the
  display if it was dark, and is answered out loud. Each message keeps its
  sender beside it rather than being flattened into one paragraph, and a long
  conversation turns pages instead of stopping at eight lines.
- Speak your reply and it sends itself after a few seconds - visibly counted
  down on the chip you are looking at, cancellable for its whole length.
  Nothing is sent that you were not shown: if the glasses went dark or lost the
  link before the transcript appeared, the clock stops and waits for you.
- Miss one, or let it expire, and it is in **Messages** in the Nexus menu:
  every conversation waiting on you, newest first, read and answered the same
  way. It updates while you are looking at it.
- Everything with a reply box is relayed, from any app. Nothing else is, and
  nothing is stored: revoke notification access and what it captured goes with
  it.

### First run without a computer

- Setting up a new pair no longer needs a PC or a cable. The phone drives the
  glasses through pairing, turns their Wi-Fi on rather than sending you to
  another app, and hands the six-digit code to the phone instead of leaving it
  in your eyes to type blind.
- Setup asks for one switch at a time and gets out of the way. A single bad
  hand-off no longer closes the door on the whole flow, the manual route gives
  up quickly instead of retrying the slow one, and finishing hands you back to
  Nexus rather than to the ROM launcher.
- Wireless Debugging navigation reads the firmware's own localized labels, so
  it works in every language that firmware ships - no Nexus translation needed.
- Setup keeps a log you can read and send when something still goes wrong.
- The product speaks one language throughout. The half-French screens are gone.

### Glasses that stay in sync

- Captures taken while nothing was listening now arrive. A photo still being
  written left the run eligible while its own bytes were settling, and never
  came back for it; scanning and settling are separate decisions now.
- The hub comes back on its own after a reboot or an app update, instead of
  waiting to be opened by hand while captures pile up on the glasses.

### The HUD

- **Bands can carry a real message.** Up to sixteen structured lines, broken
  where the sender broke them, measured and paged on the glasses themselves.
- **Bands can light a dark display** for an event worth it - at most one wake
  every five seconds across every plugin, always a short pulse, never held on.
- **A band pages unless its answers need the swipes.** One answer or none, and
  the directions turn pages while a tap still replies.
- **Surfaces can be lists**: rows with a second line, a weight that says how
  much each matters, and a selection the glasses draw themselves. A row can
  also be prose under a fixed label, which is what makes a conversation read
  like one.
- A band is answered on the firmware's verdict about a touch, never on the
  contact that opens one - starting a swipe used to count as a tap.
- Five new marks in the shared glyph set: reply, send, retry, cancel, mic.

### For plugin authors — SDK 0.9.0

- `NexusRowTone`, plus `sub`, `tone` and `selected` on `NexusCardLine` and
  `subtitle` on `NexusCard`. Reference: `docs/surface-list-rows.html`.
- `lines` on `NexusNotice` and `NexusNoticeUpdate`; notice surface contract v3.
- `wakeDisplay` on `NexusNotice` and `NexusActivity`, off by default.
- `approvedCapabilities` on the bus: your grants are true by the time you are
  told you are approved, so a plugin that pushes the instant approval lands no
  longer reads an empty grant set.
- Everything above reuses the `surfaces` grant and plugin API version 3. No
  existing plugin needs a change.

### New plugins

- **Relay 1.0.0** - phone notifications on the glasses, answered by voice.
- **Photo Sync 1.0.1** - the auto-sync fixes above.

## 1.0.48

### Activities

- A new tier between a pin and a surface: an ongoing process — a ride
  approaching, a timer running, a transfer in flight — holds a stable corner
  of the HUD. It draws as a compact chip, and the primary activity can open
  into a panel with progress, details, and up to three platform-drawn
  actions the wearer steps through with scroll and fires with a tap.
- A significant update lets the panel flare to catch the eye — throttled by
  the platform, and never by holding the screen on: an activity still cannot
  wake or keep the display, exactly like every other tier.
- An idle panel folds back to its chip after about ten seconds. A new
  Settings switch keeps the primary activity expanded instead; it is the
  wearer's preference, and no plugin can read, set, or override it.

### Notices learn to ask a real question

- A notice can now carry up to three answers, drawn as glyph chips under
  the band — the same row an activity panel uses, drawn by the same view,
  so the wearer learns it once. Scroll steps along it, the selection wraps
  and follows its answer across updates, and a tap fires the one that is
  chosen.
- A notice takes exactly one answer, of either kind. The moment it is
  given, the row leaves the band, nothing fires again, and the phone
  refuses a duplicate — measured on hardware, two temple taps 188 ms apart
  used to mean two replies sent. This deliberately changes 1.0.46
  behaviour, where an interactive band replied on every tap.
- Clearing a field of a shown notice now actually reaches the glasses: the
  phone relays the patch a plugin sent instead of re-serialising its own
  state, so an emptied footer, a withdrawn question, or a cleared row
  arrives as exactly that.

### Plugin SDK 0.6.0

- The activity tier and notice actions land in the SDK: `NexusActivity`,
  `NexusNoticeAction`, `actions` on notices and their updates, the
  `onNexusActivityAction` and `onNexusNoticeAction` callbacks, and a
  nullable `interactive` on `NexusNoticeUpdate` so a band can be asked
  again.
- The guide gains a visual reference of the notice band's four states,
  with the one-answer rule as an interactive demo
  (`docs/notice-band-states.html`).

## 1.0.47

### Phone battery

- Your phone's charge now sits in the glasses' status row, beside the clock
  and the weather: a small phone glyph and the percentage, with a plus while
  it charges. The glasses always knew their own battery; now they admit the
  phone they depend on has one too.
- The chip behaves like the ROM's own indicators. It shows on the launcher
  and its screens, follows the status row when an app like the teleprompter
  moves it, tucks in beside the clock when the weather steps out, and never
  sits on top of anything.
- Not interested? Settings has a switch. Off means off — the chip leaves
  immediately and stays gone.

### Plugin marks

- A plugin's own icon now reaches the glasses. Until now a custom mark showed
  on the phone and fell back to a generic tile in the glasses launcher, which
  never had the plugin's APK to load it from; the mark itself now travels, as
  bare geometry the glasses draw in the HUD's one green.
- The design system holds: a plugin ships a shape, never a colour, a size, or
  a look. Tests now catch a mark that drifts from the rules instead of prose
  hoping it will not.

## 1.0.46

### Notices

- Plugins can interrupt you briefly with a band across the top of your view: a
  message that just arrived, a delivery at the door, one thing that happened
  and is worth a glance. It arrives, says its piece, and leaves on its own.
- You can answer one without opening anything. Tap the band and the plugin
  hears you, even though it has no screen open and never did — which is the
  point of the whole thing. Back always dismisses, and no plugin can take that
  key away from you.
- A band claims two gestures, not your glasses. Scroll still reaches whatever
  is underneath it, the launcher still opens, and every other control keeps
  working while a notice is up.
- Nothing can leave a band in your view: it clears on its own deadline, and no
  amount of updating it pushes past a minute.

### Motion

- The HUD moves now. Bands slide in and out instead of appearing, and the whole
  interface shares one set of timings rather than each screen inventing its
  own.
- Motion marks something happening, never decoration. Nothing on the glasses
  animates in a loop while you are wearing them and walking around.

## 1.0.45

### Pins

- Plugins can leave a small panel pinned in a corner of your view — a plate
  number, a gate, a door code. It stays there while you get on with things, and
  nothing has to hold a screen open to keep it in front of you.
- A pin outlives the plugin that put it there. A plugin woken by a notification
  can push one and go straight back to sleep, which is the whole point: the taxi
  that is eight minutes out should not need an app left open to tell you its
  plate.
- Pins pushed while the glasses are asleep on a table are no longer lost. They
  are kept and delivered the moment the glasses come back, instead of failing
  silently at exactly the moment a background plugin had something to say.
- A pin that names no deadline now clears itself after thirty minutes, so a
  plugin killed before it can tidy up cannot strand one in your view. Plugins
  that know their own horizon still set it, from a second to a day.
- Pins step aside while the camera is in use, and come back afterwards.

### Speech without an account

- Transcription now works out of the box on the phone's own speech engine: no
  key, no account, nothing to pay. It is the default until you pick something
  else, and whatever you pick still wins.
- The microphone is requested where you need it, on the dictation card, instead
  of sending you off to set something up elsewhere first.
- The Speech screen tells the truth about the engine you chose. It no longer
  offers to save an API key for an engine that takes none, and the language grid
  locks itself when the engine detects the language on its own.

## 1.0.44

### Glasses that keep themselves maintained

- Manual setup no longer fails after a successful pairing. It was looking for the
  glasses' connect port over mDNS, which plenty of routers never forward; the
  glasses now hand that port to the phone directly.
- Glasses whose pairing credential is no longer accepted repair themselves: the
  refused identity is dropped and a fresh pairing runs on its own, instead of
  every later maintenance pass failing silently for the life of the install.
- Setup no longer reports itself complete while the pairing is missing, which is
  what let a unit look healthy and still be unable to refresh its own watchdog.

### Fixes

- Text fields are no longer hidden behind the keyboard — the pairing form in
  particular, where you cannot check what you typed against a code that expires.
- The glasses display stays awake while you copy a pairing code, so the dialog
  no longer closes halfway through.

## 1.0.43

### Photos Sync

- Captures taken on the glasses now copy themselves into your phone gallery, in
  the same `Download/Hi Rokid/` album Hi Rokid imports into — over the Bluetooth
  connection the glasses already have, so neither device needs Wi-Fi. Install the
  new Photos Sync plugin from the Store to turn it on.
- Sync runs while charging by default; you can set it to sync as soon as you
  capture, or only when you tap Sync now. Interrupted transfers resume where they
  stopped, and every file is checksum-verified before it reaches the gallery.
- The transfer stays out of the way of everything else on the connection: it
  pauses for a camera session, yields whenever anything else is talking, and
  keeps only one chunk in flight.
- Deleting captures from the glasses after they are safely on the phone is
  available as an opt-in, and honestly reports when the glasses refuse.

### Glasses maintenance

- The command bridge now updates itself from the installed app, so a glasses unit
  whose ADB self-arm has gone stale still receives new privileged capabilities.
- The manual setup flow keeps the glasses display awake while you copy the
  pairing code, and the phone form no longer hides behind the keyboard.

## SDK 0.3.0

- New speech session API: plugins holding the new `stt` capability can start hub
  speech sessions and receive live state, partial and final transcript callbacks,
  without ever touching raw microphone audio or provider credentials. See the
  "Speech to text" section of the plugin SDK guide.

## 1.0.42

### Speech to text

- The hub now runs cloud speech engines against the glasses microphone: pick
  OpenAI, ElevenLabs or Azure, paste your provider key, and dictation works end
  to end from the new Speech settings screen — with live partial text on
  realtime engines and on-phone voice-activity endpointing.
- Twelve transcription languages with provider-tuned handling, including
  Cantonese and both Chinese scripts.
- ElevenLabs keys show the remaining credit balance with a usage gauge that
  refreshes after every dictation.
- Plugins can request the new "Speech to text" capability to receive transcripts
  through the SDK. The grant is separate from the raw microphone grant and is
  managed from the phone permissions screen; provider keys never leave the hub.
- Provider keys are stored encrypted with the phone's hardware keystore.

## SDK 0.2.1

- Restore JitPack distribution after the `sdk-v0.2.0` build failed while
  resolving an unused Kotlin Gradle plugin.
- Make SDK releases wait for the published JitPack POM before creating their
  GitHub release, so a green release can no longer advertise a missing
  artifact.

## 1.0.41

### R08 ring compatibility

- The Rokid R08 ring can now drive the Nexus HUD end to end alongside the R08 Access Bridge companion app: a triple tap opens the Nexus launcher, ring swipes move the selection, a single tap opens the selected plugin, and a double tap goes back.
- Ring control follows you into plugin surfaces. The hub translates ring gestures into the same key input plugins already receive from the temple touchpad, so every existing plugin works with the ring without an update.
- The glasses hub exposes an OPEN_LAUNCHER broadcast endpoint, and hands the ring back to R08 Access Bridge the moment no Nexus UI is on screen (with a bounded handoff while a plugin surface is opening). Requires R08 Access Bridge with the matching "Nexus launcher" ring action.

### Plugin microphone capability

- Plugins can request the glasses microphone and receive 16 kHz mono PCM through the new SDK audio session, with the grant managed from the phone permissions screen. No Android record permission is involved; audio comes from the glasses over the hub.

### Phone app

- The phone app now supports Android 11 and newer (previously Android 12+).

## 1.0.38

- The phone now offers a forced reinstall when the glasses package exists but its hub cannot report a version.
- Wi-Fi activation continues to use the full YodaOS Wi-Fi Settings page before the incompatible panel fallback.

## 1.0.37

- Wi-Fi activation now opens the full YodaOS Wi-Fi Settings page first, matching the proven R08 Access Bridge flow.
- The incompatible Android Wi-Fi panel remains only as a final fallback instead of bouncing users back to the launcher.

## 1.0.36

- Manual setup step 3 now enables glasses Wi-Fi through the privileged local command bridge before falling back to Settings accessibility.
- The flow still waits for a connected Wi-Fi network and the real Wireless debugging page before reporting success.

## 1.0.35

- Manual setup step 3 now turns on glasses Wi-Fi before opening Wireless debugging directly.
- The phone waits until the real Wireless debugging page is visible instead of treating a Settings launch request as success.

## 1.0.34

- Manual setup now confirms the Build-number taps only after Developer options are truly enabled on the glasses.
- Developer options and Wireless debugging no longer bounce back to the launcher when step 1 did not complete; the phone explains exactly which step to retry.

## 1.0.33

- Manual pairing now has three explicit controls: six rapid Build-number taps to enable Developer options, direct Developer options, and direct Wireless debugging positioning.
- The six-tap helper targets the displayed build identifier instead of relying on the Settings language and does not automate the rest of the Settings menus.

## 1.0.32

- Direct manual Settings buttons now clear any stale Settings sub-screen before opening, so **Open Developer options** reliably returns to the main developer screen and **Show Wireless debugging** reliably positions the Wireless Debugging row even when Settings was already open.

## 1.0.31

- Manual setup is now always available from onboarding while the glasses app is installed but setup is incomplete, even when the failing transport never delivers a diagnostic.
- The manual wizard no longer drives the glasses Settings menus automatically. It provides separate **Open Developer options** and **Show Wireless debugging** buttons; the latter opens the public Developer options screen already positioned with Wireless Debugging visible for the wearer to select.

## 1.0.30

- Automatic glasses setup now has a clear recovery path: after the initial secure-transport attempt and two internal retries fail, the phone surfaces a guided **Manual setup** action.
- The manual wizard opens the required Wireless Debugging pairing screen on compatible glasses, waits for their acknowledgement, and guides the user through the remaining values without storing the six-digit code.

## 1.0.29

- Failed automatic setup now offers a guided phone-side pairing fallback that opens the required glasses settings itself. The phone waits for a glasses acknowledgement and asks for an app update instead of showing a pairing form when the glasses build is too old.
- Developer mode on the phone now exposes the manual glasses setup wizard for support and testing.

## 1.0.28

- First-run glasses setup is much more resilient: if the secure channel drops mid-arm (including during the planned adbd restart), Nexus reconnects and resumes instead of failing with a support code.

## 1.0.27

- Setup failures on the glasses now show a short support code on the retry card, so a photo of the lens is enough to diagnose what went wrong.

## 1.0.26

- Glasses app updates now ask you to turn on phone Wi-Fi before starting instead of failing during delivery.
- First-run glasses setup now waits for the glasses to join a Wi-Fi network and explains how to recover when none is connected.

## 1.0.25

- The phone now surfaces the glasses' AI-assist button presses and wearing status to plugins, opening the door to features that react to them.

## 1.0.24

- The phone now checks for app and plugin updates on its own, even if you never open Rokid Nexus — you'll get a notification the moment one is available.

## 1.0.23

- Lens opens noticeably faster when the phone's Wi-Fi is off: the glasses no longer set up a Wi-Fi Direct group they were just going to discard, connecting straight to the phone's hotspot instead.

## 1.0.22

- Lens now works even when the phone's Wi-Fi is off: the phone hosts the camera link itself, brings the glasses onto it automatically, and no setting has to be toggled by hand.
- Faster Lens connection when the phone's Wi-Fi is off — the glasses join on the first try instead of retrying.
- Long lyric lines no longer lose their last words; the text shrinks to fit instead of clipping.
- Lens is steadier in longer sessions: it recovers after a plugin update mid-session, handles camera rotation more gracefully, keeps its adaptive text layout in more cases, and reconfigures its video decoder without a brief stutter.

## 1.0.7

- The "Set up your glasses" step can open the Nexus app on the lens directly, so the wearer never hunts through the glasses launcher.

## 1.0.6

- Fix a launch crash in 1.0.5: the install Wi-Fi check needed the ACCESS_WIFI_STATE permission.

## 1.0.5

- The glasses install step now checks that phone Wi-Fi is on first — the APK travels over a direct Wi-Fi link — and offers to turn it on instead of failing with an opaque error.
- On the glasses, enabling the accessibility service flows straight into the secure self-arm; no second tap needed.

## 1.0.4

- Split the glasses onboarding into an install-only card and a dedicated "Set up your glasses" card that owns the How it works guide; drop the Manual download link.
- The glasses report their self-arm setup state to the phone, so the setup step completes exactly when the launcher appears on the lens.

## 1.0.3

- Fix onboarding steps hiding their main button whenever a secondary action was shown — the automated "Install Nexus" glasses install and the notifications "Allow" were invisible.
- Drop the redundant Skip button from the notifications step; denying the system dialog already moves the setup along.

## 1.0.2

- Fix a first-launch crash: the hub no longer starts its foreground service before the Bluetooth permission is granted, and it starts automatically once the permission arrives.
- Ask for each permission from its own onboarding step — Bluetooth, notifications (skippable), and app installs — instead of prompting cold at launch.
- Only mark the first-plugin onboarding step done once a plugin is approved.

## 1.0.1

- Fix the self-arm watchdog script line endings so the secure bootstrap installs a working watchdog.
- Return to the Nexus HUD automatically after the accessibility service is enabled in Settings.
- Slim the glasses launcher, scroll it AR-clean, and show plugin icons.
- Add a phone-side "How it works" walkthrough of the on-glasses setup.
- Report the glasses app version to the phone and offer glasses updates from there.

## 1.0.0

- First public signed release of the Rokid Nexus phone and glasses apps.
- Provides the headless plugin platform, including the Store and developer mode.
- Supports camera and Lens capabilities plus feeds, transit, lyrics, and media plugins.
