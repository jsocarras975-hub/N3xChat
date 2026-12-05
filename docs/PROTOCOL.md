# N3xChat protocol (v0.4)

**This protocol is open.** Anyone may build bots, alternative clients, or
relay-compatible servers against this spec without permission, accounts,
or approval. This document plus `bots/bot-api.js` (a working reference
implementation) are enough to interoperate.

## Identity

- Each participant (person or bot) has an **X25519 keypair**, generated
  locally. Raw keys are 32 bytes; on the wire they are standard base64.
- `keyHash = lowercase hex SHA-256(raw public key)` - the participant's
  stable address on the relay.
- A **bot token** (issued by the in-app N3x BotFather chat, or built by
  any tool) is `n3xbot1_` + base64url(JSON `{v:1, username, pub, priv,
  relay}`) with keys base64. A token is just a portable encoding of a
  keypair - there is no token server and no central registry.

## Cryptography (must match exactly)

- Pairwise key: `SHA-256( X25519 ECDH(myPriv, theirPub) )` used as an
  AES-256 key. (Node: `crypto.diffieHellman` on `x25519` keys returns
  the raw 32-byte shared secret.)
- Message encryption: **AES-256-GCM**, fresh random 12-byte nonce per
  message. Ciphertext bytes = `cipher output || 16-byte GCM tag` (the
  layout Java's `Cipher.doFinal` produces; in Node, append
  `cipher.getAuthTag()`).
- Group key: a random 32-byte AES key, distributed to members inside a
  pairwise-encrypted invite (below); group payloads are encrypted with
  it using the same AES-256-GCM layout.
- There is **no double ratchet** (not the Signal protocol): one pairwise
  key per pair, uniqueness from per-message nonces.

## Relay HTTP API

Base URL is wherever a relay runs. Since v0.3 the default is the
hosted server, `https://n3xchat-relay.n3xuskonc3ptz.workers.dev`,
built into the app and the bot SDK (self-hosting is an advanced
override). The app and bots are configured with
it). All bodies are JSON. Storage is in-memory; a restart drops
undelivered envelopes, directory entries, and public group listings
(clients re-register on start).

| Route | Body / params | Result |
|---|---|---|
| `GET /health` | - | `{ok, service, keys, directory, publicGroups}` |
| `POST /register` | `{keyHash}` | notes that a key exists |
| `POST /send` | `{to, from, nonce, ciphertext}` (keyHashes hex; nonce/ciphertext base64) | queues one envelope for `to` |
| `GET /inbox/:keyHash` | - | `{messages:[{from, nonce, ciphertext, ts}]}` - **deletes on fetch** |
| `POST /directory/register` | `{username, keyHash, pubKey, displayName, bio, isBot, commands, ownerKeyHash}` | creates/updates a directory entry. Username must match `^[a-z0-9_]{3,20}$`. `409` if the username belongs to a different keyHash; the same keyHash may update its own entry. `commands` (bots): up to 20 `{command, description}`, command `^[a-z0-9_]{1,32}$`. `ownerKeyHash` optional (BotFather sets it to the creator's keyHash). |
| `GET /directory/lookup?username=X` | - | `{entry}` or `404` |
| `GET /directory/search?q=X` | - | `{results:[entry...]}` up to 20, username/display-name substring |
| `GET /directory/byhash?keyHash=H` | - | `{entry}` or `404` - resolve a sender's public key (bots use this to reply) |
| `POST /directory/remove` | `{username, keyHash}` | deletes the entry **only if** `keyHash` matches the entry's own keyHash (`403` otherwise, `404` if absent) |
| `POST /groups/public` | `{groupId, name, topic, creatorKeyHash, groupKeyB64}` | creates/updates a public group listing (members preserved) |
| `POST /groups/public/join` | `{groupId, keyHash, displayName}` | adds a member, returns `{group}` |
| `GET /groups/public` | - | `{groups:[{groupId, name, topic, creatorKeyHash, groupKeyB64, members:[{keyHash, displayName}]}]}` |
| `POST /live/start` | `{hostKeyHash, username, displayName, title, visibility:"public"\|"group", groupId?, liveId?, liveKeyB64}` | registers a v0.4 Live stream, returns `{liveId, stream}`. `liveId` may be client-generated (16-64 hex chars) or server-generated. `liveKeyB64` is the host-generated per-stream AES key (base64, 32 bytes) |
| `POST /live/heartbeat` | `{liveId, hostKeyHash}` | host-only (`403` on mismatch, `404` if gone/expired); refreshes the stream's expiry, returns `{viewerCount}`. Streams with no heartbeat for >60 s are expired from listings |
| `POST /live/end` | `{liveId, hostKeyHash}` | host-only (`403`/`404` as above); removes the stream |
| `POST /live/join` | `{liveId, viewerKeyHash, displayName}` | adds a viewer, returns `{stream}`. Hard cap **8 viewers**: the 9th join gets `409 {error:"stream full", viewerCount:8}`. Re-joining with the same keyHash is idempotent; the host joining its own stream is a no-op |
| `POST /live/leave` | `{liveId, viewerKeyHash}` | removes the viewer, returns `{viewerCount}` |
| `GET /live/list` | `?groupId=X` or `?liveId=Y` | `{streams:[stream...]}`. Default: active **public** streams. `groupId` returns that group's streams; `liveId` returns just that stream (any visibility). Expired streams are filtered (and deleted) lazily |

A *stream* view is `{liveId, hostKeyHash, username, displayName, title,
visibility, groupId, liveKeyB64, startedAt, viewerCount,
viewers:[{keyHash, displayName}]}`.

A directory *entry* is `{username, keyHash, pubKey, displayName, bio,
isBot, commands, ownerKeyHash}`.

## Message payloads (the decrypted plaintext of an envelope)

1:1 messages (pairwise-encrypted):

| Payload | Meaning |
|---|---|
| any text not starting with `{` or the invite marker | plain text message (v0.1 format; still canonical for text) |
| `{"kind":"sticker","text":"<emoji>"}` | sticker |
| `{"kind":"text"|"sticker","text":"...","buttons":[{"label":"...","data":"..."}]}` | message with inline buttons (bots) |
| `{"type":"callback","data":"...","label":"...","from":"<keyHash>"}` | button tap, user -> bot |
| `"\u0001GROUP_INVITE:" + JSON` | group invite control payload (never displayed) |

Group invite JSON: `{type:"group_invite", groupId, groupName,
groupKeyB64, isPublic, topic, members:[{keyHash, displayName, pub}]}`.

Group messages are a JSON payload encrypted with the **group key**, then
fanned out as ordinary relay envelopes (one per member):

`{type:"group", groupId, senderName, senderHash, text,
kind:"text"|"sticker", ts}`

Receivers route an envelope by trying, in order: (1) each known group
key - a successful decrypt whose `groupId` matches routes it to that
group; (2) the pairwise key for the sender (unknown senders are
dropped).

**Public groups are not private:** their `groupKeyB64` is published in
the listing so anyone can join, read, and post.

## Live payloads (v0.4 Kik Live)

Live signaling, chat and reactions ride the ordinary envelope system
(`POST /send` / inbox), encrypted with the stream's **live key** - a raw
AES-256 key the host generates at `/live/start` and the backend returns
in stream listings and join responses. Any participant who can see the
listing can therefore decrypt them: **Live payloads are NOT
end-to-end encrypted.** (WebRTC media itself is encrypted in transit by
WebRTC's DTLS/SRTP; it is likewise not E2E in the chat sense.) Live
payloads are never stored in conversation history; stream chat exists
only on the Live screens.

| Payload | Meaning |
|---|---|
| `{"type":"live_offer","liveId","from","fromName","to","sdp"}` | WebRTC SDP offer, host -> one viewer |
| `{"type":"live_answer","liveId","from","fromName","to","sdp"}` | WebRTC SDP answer, viewer -> host |
| `{"type":"live_ice","liveId","from","fromName","to","candidate":{"sdpMid","sdpMLineIndex","candidate"}}` | one ICE candidate, either direction |
| `{"type":"live_chat","liveId","from","fromName","text","ts"}` | stream chat line, broadcast to host + all current viewers |
| `{"type":"live_react","liveId","from","fromName","emoji","ts"}` | ephemeral reaction (the app sends ❤️), broadcast like chat |

Flow: the viewer joins via `POST /live/join`; the host polls
`GET /live/list?liveId=...` and sends a `live_offer` to each new viewer
(one PeerConnection per viewer - a mesh, capped at 8); the viewer
answers; both sides trickle `live_ice`. While a Live screen is open the
app polls its inbox about once a second (instead of the usual ~12 s) so
signaling completes in seconds. ICE uses public STUN only
(`stun:stun.l.google.com:19302`); there is no TURN server, so some
strict NATs / carrier networks will fail to connect.

Receivers route an envelope by trying, in order: (1) each known group
key; (2) each registered live key - a successful decrypt whose `liveId`
matches dispatches to the open Live screen; (3) the pairwise key for
the sender.

**Bot group copies:** when a group member who is a bot is also the
sender's contact, the app additionally sends that bot a pairwise copy of
every group message as plain text `"[Group: <name>] <sender>: <text>"`
(stickers: `"... [sticker] <emoji>"`), so pairwise-only bots receive the
full group feed. This is full-rights behavior: bots in a group receive
all group messages, not only mentions.

## Directory privacy tradeoff

The relay learns nothing about invite-only users beyond key hashes and
ciphertext. Directory registration is opt-in and publishes username,
display name, bio, public key (and for bots: command list, owner hash)
to anyone who queries the relay.
