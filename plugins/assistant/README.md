# Assistant

Phone-side Rokid Nexus voice assistant plugin.

Hold the assist button, ask out loud: the words transcribe live on the HUD, then
the answer streams into the band, is spoken aloud, or hands over in place to a
native Ink page. The *Start with* setting can also let the wearer type: a *Type*
chip while it listens, or *Type*, which opens the field without the
microphone. The band then becomes the text field, typed from the phone's
Keyboard & remote, which comes up on its own, and Enter sends the question down
the same path as speech (`EditableSurfaceField.inNotice`; a card on glasses hubs
before 1.4.13, voice on older ones). *Voice* is the default. Picking Assistant in the glasses launcher listens at once, no
button needed; tap the card to ask again. The wearer hands the assist button to
Nexus or back to Rokid's assistant on the phone, under the *Replace the glasses
assistant* permission; pausing it there does not touch the plugin's grant.
The model can take one photo through the glasses camera when the question needs
eyes, and it can set reminders and timers, take notes, and
add, list, or delete events in the phone calendar. An *Add note* button on the
phone's *Notes & calendar* page opens an editable card on the glasses for a typed
note instead — no model call, no microphone — while Assistant is open there.

Answers come from the provider the wearer picks in Settings: a ChatGPT plan
(OAuth, no key to paste), or an API key for OpenAI, OpenRouter, MiniMax,
DeepSeek, GLM (Z.ai), Hermes, or any OpenAI-compatible server. Every API preset
speaks the same chat-completions SSE dialect through one generic client
(`OpenAiCompatProvider`), except GPT-6 models on the OpenAI preset's own endpoint,
which go through the Responses API (`OpenAiResponsesAdapter`); the preset
catalog lives in `ProviderCatalog.kt`.
Each provider keeps its own encrypted key, model, and endpoint.

**Live voice.** Tap stays the default. In *Live voice*, choose Gemini Live
or OpenAI Realtime and supply that engine's API key. OpenAI shares the OpenAI
provider key. A ChatGPT subscription alone does not provide Realtime API access.
Both engines use their own fixed WebSocket endpoint, independent of the selected
Tap provider and its base URL. The model ID can be changed per engine.

With a key and the glasses connected, tap *Start Live* on the phone or
*Go Live* on a completed Tap answer. Choosing *Live* as the voice mode makes
Open app and the assist button start it directly. The selected engine receives
glasses microphone audio, recent text from the current conversation when
history is enabled, and results from tools it calls. API charges may apply.
Completed turns follow the same conversation-history preference. Assistant
does not save audio or Live images.

On the glasses the notice band shows your words as they are recognised, then the
written reply, spoken or not, with your question kept on one line under it.
OpenAI sends recognised text once you pause; Gemini sends it while you speak. The
band leaves after its reading time, or once a spoken reply ends. Tap or Back
sends it away until your next turn. Its title shows when the microphone or
camera is on. The glasses hub keeps CAM visible during continuous capture.

Open the Live activity in the launcher to read the conversation, mute voice,
control the camera or end the session. Earbuds allow interruption while speaking.
On glasses speakers the microphone feed pauses during playback and briefly
afterwards. Unverified audio routes get text replies. Muting pauses voice only.
With Vision on, ask for a single glance to take one photo. On supported hubs,
press *Vision* or ask Live to watch continuously for up to a minute. Live sends
an in-memory preview about every two seconds, with a CAM countdown. Press
*Vision off* or ask it to stop watching. Removing the glasses, ending Live or
disabling Vision immediately stops capture. Older hubs show *Photo* for a single
shot. A failed stream never triggers repeated photos. With Vision off, Live has
no camera access. Removing the glasses for
ten seconds, five minutes without speech, losing the link or microphone, or a
failed connection ends Live.

Live uses the existing local productivity, calendar, Workspace search and
approved plugin tools. Operations requiring Assistant's dedicated confirmation
screen, including sending a Relay message, remain available through Tap.

**On the phone.** The Assistant page opens on *Live conversation* when Live has a
key (*Start Live*, or its controls while it runs), the last exchange, the saved
conversations and the background tasks, then one row per group of settings: *AI
provider*, *Answers & voice*, *Live voice*, *Background agent*, *Memory & files*, *Notes &
calendar*. A finished background task opens as a page, with its sources and
steps folded under the report.

**Current models.** Settings checks every configured provider's model catalog
on opening, reusing a list for up to six hours, and refreshes again while the
screen stays open. **Refresh** in the model list checks immediately. The *Model* row opens
a searchable list, including newly published IDs without an APK update. API
providers use their configured `/models` endpoint; ChatGPT uses its authenticated
Codex catalog. The selected model stays selected even when a refreshed catalog
no longer lists it. A catalog entry is not a guarantee of quota or access.

Lists and advertised photo/reasoning capabilities are cached per provider,
endpoint and account/key. Failed or unsupported catalog requests keep the last
successful list; before the first success, built-in suggestions remain available.
API providers also retain manual model-ID entry and a photo override when the
catalog does not declare image support. Providers without a compatible catalog
still need a manual ID or updated built-in suggestions. Discovery updates model
IDs and declared capabilities, not an incompatible future authentication or
inference protocol. Model-list requests use the provider's saved credentials;
catalogs contain no saved credentials and no third-party catalog service is used.

Tools go through `AssistantToolRegistry`, and every structured provider runs
them through one shared loop (`AssistantToolLoop`): up to four tool rounds and
eight executed calls per turn, one at a time, with no new round once 60 seconds
have passed, and a tool-free final reply only once the budget is spent. A pass
in progress is never cut, so a long answer streams to its end. One execution
phase spans the turn, so the once-per-turn guards on built-in actions,
calendar deletion among them, hold across rounds. The
text tools (notes, reminders, timers, calendar) are offered to every provider;
only `take_photo` additionally requires a model that can see, and photos are
stripped gracefully for models that cannot. `render_ink_page` and
`render_template` can turn suitable results into the same strict compiled Ink
surface exposed by the public Nexus SDK; the template tool offers seven bounded
layouts. The *Drawn answers* setting decides which of the two the model is
offered: *Templates* by default, *Free pages* for both, or *Off* for none,
which keeps every answer as text in the band. A server that rejects tools
outright is retried once without them.

**Plugin operations.** With a phone hub that routes skills, Assistant asks
each turn which plugin operations the wearer approved for it (the
`skills_client` grant, requested through its own metadata key) and offers them
under their hub aliases (`sk_…`). The provider's description reaches the model
as data, never as instructions. Results come back with their status spelled
out, so a failed, uncertain, or merely accepted call is never read as done,
and references stay opaque hub handles. The conversation keeps each
provider's latest focus, such as Transit's stop, line, direction, board time,
and the departure just mentioned, so "and the one after that?" continues from
it. When a result needs the wearer to choose, up to three choices appear as
chips on the answer band; a chip starts a new turn and cannot be imitated by
text. Plugin operations are not offered through the Hermes text bridge.

**Messages through Relay.** With both plugins' Skills access approved, ask Assistant
to draft a reply. The glasses show Relay's exact recipient and text; only tapping
**Send** dispatches it. Cancel, Back, timeout, a lost connection, or a new question
never send. The result reports a handoff to the messaging app, not delivery.

Reading has separate approvals in **Nexus → Plugins → Relay → Plugin access**:
**Find conversations Assistant can read** and **Share conversation text with Assistant's AI**.
They start disabled. The latter shares the requested conversation's text with the
chosen AI provider. Assistant is instructed to use them only when the wearer explicitly
asks to read, summarize, or consult their messages; asking to send supplied text does
not ask it to read the conversation. A last-message question reads the latest message
not identified as ours; a conversation question can read all the retained messages,
including our replies, in pages. Relay captures notification text in memory, not the
app's full history, so older messages can be missing. Hidden text and disallowed source
apps remain unavailable. Reading neither marks messages as read nor sends a reply.

**Workspace.** A local folder picked in Settings becomes something to ask
about. Assistant indexes Text, Markdown, Word, PDF, and image files there, up
to 100 files, reading scanned pages and photos with on-device text recognition
while indexing so a question never waits for it. Each question carries at
most 2,500 characters of relevant passages, with any provider including
Hermes, and the answer cites the file, and the page for a PDF. On structured-tool providers
`search_workspace` looks once more for what those passages missed, and with an
image-capable model `view_workspace_page` shows it the one cited page or
image. Retrieval is lexical. The index persists across sessions; turning
Workspace off or losing folder access clears it, and cloud or unverifiable
document providers are refused. Passages and viewed pages do reach the chosen
AI provider.

A Hermes backend runs its tools server-side and never returns a client tool
call, so the same twelve phone tools are described in the system prompt and
asked for on one private control line (`[[NEXUS_TOOL]]` plus a JSON object, or
an array of them). The provider filters that line out of the stream, executes
the calls in order, and replays the turn with their results as plain text. Ink
is deliberately absent from that bridge.

Ink requires the separate `ink_surface` grant and a live compatible renderer.
When either is unavailable, Assistant keeps the text answer and ordinary card
path. The listening notice and final surface belong to one display episode, so
the scoped wake lock spans the band-to-card/Ink handover and ends with the
answer rather than leaving a dark panel midway through it. A successful Ink
handover retires the tool progress notice; only a failed render restores the
progress band while Assistant prepares the text fallback.
These are Nexus surfaces rendered with native glasses Views, not windows from
Rokid's private AIUI runtime.

Calendar access is local to the phone plugin. It uses Android's Calendar
Provider under the standard `READ_CALENDAR` and `WRITE_CALENDAR` runtime
permissions; it is not a Nexus descriptor capability, SDK surface, receive
prefix, or bus route. The *Notes & calendar* page owns that consent. Calendar failures
are reported to the model instead of being hidden, and deletion proceeds only
when one event exactly matches both title and start time. Multiple matches are
left untouched. The provider identity is checked again immediately before the
guarded delete, and a recurring series is deleted only after an explicit
whole-series request.

Reminders and timers persist in app-private JSON stores and fire through
`AlarmManager` even when the plugin is closed: a short-lived foreground service
posts the phone notification and raises a notice on the glasses (a pin when the
link is down), and a boot receiver reschedules what is still pending. This is
the sanctioned scheduled-delivery exception to the dormant-plugin policy —
see [plugins/AGENTS.md](../AGENTS.md) §1.

Conversations thread with an idle window, ChatGPT memories and local notes ride
along in the system prompt, and a Personality box holds the wearer's standing
instructions. Notes and reminders live on the *Notes & calendar* page.

Build and test:

```powershell
.\gradlew.bat :plugin-assistant:testDebugUnitTest :plugin-assistant:assembleDebug -PskipCxrGlobal=true
```
