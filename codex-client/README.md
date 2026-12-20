# Codex app-server client

This experiment isolates the Kotlin client from the Android account and history
stores. It ports the direct app-server approach in [the Agents prototype](https://github.com/Anezium/Rokid-Nexus/tree/eeb9add79/plugins/agents)
to the [Codex 0.179.0 protocol](https://github.com/openai/codex/tree/rust-v0.179.0/codex-rs/app-server).
It has no Litter runtime dependency. The existing Assistant APK continues to
use its Codex login, conversation store and Responses client unchanged.

## Connection lifetime

- Create a client for one profile and one foreground owner. Use a child with
  private stdio or a remote server with WSS. Only numeric loopback endpoints
  allow plain WS. Supply a dedicated server credential for remote access.
  Keep the Codex account on its host. The server owns its tools and policy.
- Keep the client in a Kotlin `use` block. The supplied scope owns the I/O
  jobs. The event callback runs on the reader and must return promptly.
  Interactive server requests receive a JSON-RPC error. The client requests
  read-only filesystem access and untrusted command approval on start/resume.
  This is a protocol experiment. Do not expose a server on the public Internet.
- Pick a thread from a folder-scoped page or start one. Bind each returned
  `TurnRef` to the original host and account in the caller. Steer and interrupt
  only the recorded turn. An interrupt acknowledgement means stop requested.
  A timeout leaves the outcome unknown. Never automatically repeat a submit.
- On reconnect, open a fresh client. Use metadata-only resume and
  `thread/turns/list` for full items in pages of ten turns. `recover` searches
  up to six pages for one exact receipt. A missing result is inconclusive.
  Use `history` for explicit paging beyond that window. The 2 MiB frame limit
  can still exclude an individual large result. A disconnection during a
  request ends its waiter. Stream previews are disposable. Create a fresh
  `TurnPreview` for each connection and turn.
- Persistent mission storage, delivery while closed, app-server approval UI
  and Assistant routing remain separate work. There is no polling service.

## Tests

Run `./gradlew :codex-client:test -PskipCxrGlobal=true`. The real-process
test additionally requires `NEXUS_CODEX_TEST_EXE` set to an absolute path
to the native Codex 0.179.0 executable. The test uses a temporary home,
a loopback model fixture and no user credentials. It starts a turn, closes
the process, reconnects to a fresh server and reads the saved answer by ID.
Without the executable only that test is skipped.

Inspect the targeted protocol with
`codex app-server generate-json-schema --out build/codex-check/schema`.
The [Android probe](../codex-probe/README.md) consumes the same client.
