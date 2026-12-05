# N3xChat

Kik-style private messaging for a small circle: usernames, groups,
public groups, stickers and an open bot platform - with end-to-end
encryption and no phone numbers or email.

- **Android app** (Kotlin + Jetpack Compose) in `app/`
- **Hosted server** (Cloudflare Worker + Durable Object) in `hosted/` -
  the built-in backend every install uses by default:
  `https://n3xchat-relay.n3xuskonc3ptz.workers.dev`
- **Relay server** (dependency-free Node.js) in `server/` - the
  self-host option (advanced); same API as the hosted server.
- **Bot SDK** (dependency-free Node.js) in `bots/` - see `bots/BOT_API.md`
- **Wire protocol** in `docs/PROTOCOL.md` - open; anyone may build
  clients or bots against it without permission.

## How it works

1. On first launch you pick a display name. The app generates a
   Curve25519 (X25519) keypair on the phone; the private key is stored
   encrypted with a key held in the Android Keystore.
2. Your **Kik Code** (invite code + QR) contains only your public key,
   display name, and relay URL. Friends paste it to add you - or find
   you by username if you opt into the directory (below).
3. Messages are encrypted on the phone and decrypted only by the other
   phone. The relay is a store-and-forward box that deletes each
   envelope once the recipient picks it up.

## Encryption, stated plainly

- X25519 ECDH between the two phones' keypairs; the shared secret is
  hashed with SHA-256 to form an AES-256 key per contact pair.
- Every message body is AES-256-GCM with a fresh random 12-byte nonce.
- **Group transport (unified for private and public groups):** each
  group has a random 32-byte AES key. The creator distributes it to
  members inside the existing pairwise-encrypted 1:1 channel as a
  control payload. Group payloads are encrypted with the group key and
  fanned out as one ordinary relay envelope per member; receivers try
  their known group keys first, then fall back to pairwise decrypt.
- This is **not** the Signal protocol - there is no double ratchet, so
  the same pairwise/group keys protect every message (per-message
  nonces keep each encryption unique). Good enough for a private circle
  of friends; not a replacement for Signal for high-risk use.

## v0.4.0 - Kik Live

- **Live video streaming, Kik-style:** tap **Go Live** in Discover (or
  inside a group chat for a members-only group stream), set a title,
  and you are broadcasting your camera + mic. Active public streams are
  listed in Discover with host, title and viewer count; group streams
  appear as a banner in their group chat.
- **Small-circle mesh, capped at 8 viewers:** each viewer connects
  directly to the host phone over WebRTC (peer-to-peer mesh - there is
  no broadcast server). The host's upload bandwidth pays for every
  viewer, which is why the cap is 8 and why this is a friends-scale
  Live, not a Twitch-scale one.
- **Stream chat + ❤️ reactions** among host and viewers while live.
  Chat lines are ephemeral: they are never written to conversation
  history.
- **Honest encryption note:** WebRTC media is encrypted in transit
  (DTLS/SRTP, built into WebRTC), and signaling/chat payloads are
  AES-256-GCM envelopes keyed with a per-stream key the backend hands
  to anyone who can see the listing - so Live is **not** end-to-end
  encrypted like 1:1 chats, and the app says so on the Go Live screen.
- **Signaling rides the existing relay:** SDP offers/answers and ICE
  candidates are typed payloads (`live_offer`, `live_answer`,
  `live_ice`, `live_chat`, `live_react`) in the normal envelope system;
  the Live screens poll the inbox about once a second so calls connect
  in seconds. Live directory endpoints: `POST /live/start`,
  `/live/heartbeat` (~20 s; streams silent for >60 s expire),
  `/live/end`, `/live/join`, `/live/leave`, `GET /live/list`.
  Protocol proof: `node live/live-test.js` (18 signaling/directory
  checks against the hosted relay, all passing at release time).
- **NAT note:** STUN only (`stun:stun.l.google.com:19302`), no TURN
  server - some strict NATs and carrier networks may fail to connect,
  as with any STUN-only WebRTC.
- **Library note:** Google's old `org.webrtc:google-webrtc` artifact is
  no longer on Maven Central, so the app uses GetStream's maintained
  libwebrtc fork (`io.getstream:stream-webrtc-android`, same
  `org.webrtc` API) from Maven Central.
- The self-host Node relay (`server/server.js`) implements the same
  `/live/*` endpoints (in-memory; parity verified with the same test
  suites).

## v0.3.0 - hosted by default (no relay to run)

- **Zero setup, Kik-style:** the app and the bot SDK ship with the
  hosted N3xChat server built in. Install, pick a display name (and an
  optional @username), and message - nobody needs Termux, a relay URL,
  or a server of their own. The old Termux relay is **not** needed any
  more.
- **Persistent backend:** the hosted server stores the directory,
  public group listings and pending envelopes in a Durable Object's
  persistent storage - they survive restarts and redeploys (verified
  live: entries read back after a redeploy). The v0.1/v0.2 in-memory
  Node relay lost them on every restart.
- **Self-hosting is now the advanced option:** set a custom relay URL
  in Profile (or `N3XCHAT_RELAY` / a token for bots) to use your own
  `server/server.js` instead. Installs that already had a custom URL
  keep using it.

Everything from v0.2.0 (below) still applies.

## v0.2.0 scope

- 1:1 text chats + **stickers** (24-emoji picker, rendered large)
- **Username directory (opt-in):** set an @username in Profile to become
  searchable in Discover and addable without an invite code. Privacy
  tradeoff, stated plainly: the relay then learns your username,
  display name, bio and public key. No username = invite-only, as v0.1.
- **Private group chats** (E2E encrypted with the group key; sender
  names shown; bots may be members).
- **Public groups / Discover:** anyone can create and join listed
  groups. **Public groups are NOT private** - the group key is
  published in the listing so anyone can join, read and post. The app
  labels this in the UI.
- **Bots, Telegram-style with full build rights:** self-serve, no
  approval or allowlist. Create bots in the app via the pinned
  **N3x BotFather** chat (`/newbot` -> token), or directly with the SDK
  key-file mode. Bots are X25519 identities flagged in the directory,
  so bot chats stay E2E. Bots get text, stickers, inline buttons +
  callbacks, published command lists, and **all** messages of groups
  they belong to. Guide: `bots/BOT_API.md`. Interop proof:
  `node bots/interop-test.js` (10 protocol checks against the real
  relay, all passing at release time).
- Tabs: Chats (contacts + groups, BotFather pinned), Discover (username
  search + public groups), My Kik Code (invite QR/code + add by paste),
  Profile (username/bio/avatar/relay URL).
- In-app polling every ~12 s while the app is open (no FCM push).

Not in v0.2: Kik Live / video streaming (shipped in v0.4, above),
photos/media, voice, push notifications, camera QR scanning (paste is
the supported path), bot webhooks (polling only).

## Run your own relay (advanced / self-hosting)

You do **not** need this to use N3xChat - the hosted server above is
the default for the app and the bot SDK. Self-host only if you want to
run the backend yourself:

```sh
cd server
node server.js        # PORT env var, default 8787
```

Then set the relay URL in the app under Profile (advanced). The relay
is backward compatible with the v0.1 app endpoints. See
`server/README.md` for deploy notes. Note the self-host relay is
in-memory: a restart drops undelivered envelopes, directory entries
and public group listings (apps and bots re-register automatically on
start / next sync). The hosted server does not have this limitation.

Hosted deployment notes (Cloudflare Worker + Durable Object) live in
`hosted/README.md`.

## Build the app

GitHub Actions (`.github/workflows/android.yml`) builds the debug APK on
every push to `main`. Locally: `./gradlew assembleDebug` with JDK 17 and
Android SDK 36.
