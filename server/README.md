# N3xChat relay server

A tiny store-and-forward relay for the N3xChat Android app and bots. It
has **zero dependencies** - just Node.js (v16+).

## Run it

```sh
node server.js
# or choose a port:
PORT=8787 node server.js
```

Check it: `curl http://localhost:8787/health` -> `{"ok":true,...}`

## Deploy it

Anywhere Node runs: a VPS, Render/Railway/Fly (set the start command to
`node server.js` and let the platform set `PORT`), or a home box / phone
server with a tunnel. Two things matter:

1. **HTTPS.** Put it behind TLS (the host's built-in HTTPS, a reverse
   proxy like Caddy/nginx, or a Cloudflare tunnel). The app should be
   given an `https://` relay URL.
2. **Tell the app.** In N3xChat: Profile -> Relay server URL -> your
   `https://...` address. Regenerate/share fresh invites afterwards so
   they carry the right relay URL too.

## How it works

| Route | What happens |
|---|---|
| `POST /register` `{keyHash}` | Notes that a key exists (a key hash is the SHA-256 of a public key). |
| `POST /send` `{to, from, nonce, ciphertext}` | Queues one encrypted envelope for `to`. |
| `GET /inbox/:keyHash` | Returns all pending envelopes for that key and deletes them. |
| `POST /directory/register` | (v0.2, opt-in) Publishes a username directory entry `{username, keyHash, pubKey, displayName, bio, isBot, commands, ownerKeyHash}`. 409 if the username is held by a different keyHash. |
| `GET /directory/lookup?username=X` | One directory entry or 404. |
| `GET /directory/search?q=X` | Up to 20 matching directory entries. |
| `GET /directory/byhash?keyHash=H` | Directory entry for a key hash or 404 (bots resolve senders with this). |
| `POST /directory/remove` `{username, keyHash}` | Deletes an entry only if `keyHash` matches the entry's own keyHash. |
| `POST /groups/public` | (v0.2) Creates/updates a public group listing (group key published on purpose). |
| `POST /groups/public/join` | Adds a member to a public group listing. |
| `GET /groups/public` | All public group listings, with member key hashes. |
| `POST /live/start` | (v0.4) Registers a Kik Live stream `{hostKeyHash, title, visibility, groupId?, liveKeyB64}`; returns `{liveId, stream}`. |
| `POST /live/heartbeat` | Host-only; refreshes stream expiry (>60 s silent = expired). |
| `POST /live/end` | Host-only; removes the stream. |
| `POST /live/join` / `POST /live/leave` | Viewer tracking; hard cap 8 viewers (9th join = 409). |
| `GET /live/list` | Active public streams; `?groupId=` for a group's streams, `?liveId=` for one stream. |

The v0.1 routes are unchanged and backward compatible with the v0.1 app.

Storage is **in-memory**: restarting the server drops undelivered
envelopes, directory entries, and public group listings (apps re-register
on start/sync; bots on `register()`).

What the server sees: for the v0.1 routes, only key hashes and
ciphertext - never plaintext, private keys, or display names. The v0.2
directory is opt-in: registered users/bots publish their username,
display name, bio, and public key by choice. Public group listings
publish the group key on purpose (public groups are not private).
