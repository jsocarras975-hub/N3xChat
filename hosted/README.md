# N3xChat hosted server

The built-in backend for N3xChat v0.3+. Every install of the app and
every bot using the SDK talks to it by default - nobody has to run a
relay (this replaces the v0.1/v0.2 Termux relay).

- **Public URL:** https://n3xchat-relay.n3xuskonc3ptz.workers.dev
- **Runtime:** Cloudflare Worker (`worker.js`) on Juan's Cloudflare
  account, workers.dev subdomain `n3xuskonc3ptz`
- **Storage:** a single Durable Object (`RelayDO`, SQLite-backed
  storage) named `global`. All relay state (inboxes, directory, public
  groups) lives in its persistent storage and survives restarts and
  redeploys. One global object also serializes requests, so semantics
  match the Node relay exactly (delete-on-fetch, 409 on username
  conflict). An earlier KV-backed port was rejected for this role: KV
  writes/deletes can take up to a minute to become visible worldwide,
  which broke delete-on-fetch and directory-remove checks.
- **API:** identical to `server/server.js` (the self-host relay) - see
  `docs/PROTOCOL.md`. The Node server stays as the advanced self-host
  option; the two implementations must be kept in sync.
- **v0.4 Kik Live:** stream records live under `live:{liveId}` keys in
  the same Durable Object. Expiry is lazy: listings and lookups drop
  (and delete) streams whose last heartbeat is >60 s old; no cron or
  alarm is involved. The redeploy procedure below is unchanged from
  v0.3 (same migration tag `v1`, no new bindings).

## Redeploying

Uploads go through the Cloudflare API (Workers Scripts). The upload is
a multipart PUT to
`/accounts/<account-id>/workers/scripts/n3xchat-relay` with parts:

- `metadata` (JSON): `main_module: "worker.js"`,
  `compatibility_date: "2025-01-01"`, one binding
  `{type: "durable_object_namespace", name: "RELAY", class_name: "RelayDO"}`,
  and `migrations`.
- `worker.js`: this file, content type `application/javascript+module`.

Migrations: the FIRST upload used
`{"new_tag": "v1", "steps": [{"new_sqlite_classes": ["RelayDO"]}]}`.
Every later upload must instead send
`{"old_tag": "v1", "new_tag": "v1", "steps": []}` or the API rejects it
with a migration-tag precondition error (412).

The KV namespace `n3xchat-relay` created during the first hosted
attempt is unused by the current Worker (kept, harmless).

## Verification (2026-12-04, v0.4.0 release)

Against the public URL above, after redeploying with the `/live/*`
endpoints:

- Relay smoke suite: **44/44 passed** - the 25 baseline checks below
  plus 19 live checks (start validation, public vs group listing
  filters, join idempotence, heartbeat/end host auth 403, the 8-viewer
  cap with a 409 on the 9th join, leave, end, join-after-end 404).
- Live signaling test: **18/18 passed** -
  `node live/live-test.js` against the hosted relay (start -> list ->
  join -> offer/answer/ICE both ways -> chat -> react -> leave -> end,
  all payloads AES-256-GCM under the per-stream live key).
- Node self-host parity: both suites also pass against a local
  `server/server.js` (44/44 and 18/18).

## Verification (2026-12-04, v0.3.0 release)

Against the public URL above:

- Relay smoke suite: **25/25 passed** (health, register/send/inbox
  delete-on-fetch, directory register/update/409/lookup/search/byhash/
  remove incl. 403+404, public groups create/join/list, bot entries
  with command filtering).
- Bots interop test: **10/10 passed** with
  `RELAY_URL=https://n3xchat-relay.n3xuskonc3ptz.workers.dev node bots/interop-test.js`.
- Persistence: a directory entry written before a full script
  redeploy (new deployment id) read back identically afterwards.
