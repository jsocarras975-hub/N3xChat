# N3xChat

Private, end-to-end encrypted, invite-only messaging for a small circle -
no phone numbers, no email, no accounts, no public directory.

- **Android app** (Kotlin + Jetpack Compose) in `app/`
- **Relay server** (dependency-free Node.js) in `server/`

## How it works

1. On first launch you pick a display name. The app generates a
   Curve25519 (X25519) keypair on the phone; the private key is stored
   encrypted with a key held in the Android Keystore.
2. Your **invite** is a text code (also shown as a QR) containing only
   your public key, display name, and relay URL. You send it to friends
   however you like; they paste it into N3xChat to add you.
3. Messages are encrypted on the phone and decrypted only by the other
   phone. The relay is a store-and-forward box that sees nothing but
   public-key hashes and ciphertext, and deletes each envelope once the
   recipient picks it up.

## Encryption, stated plainly

- X25519 ECDH between the two phones' keypairs; the shared secret is
  hashed with SHA-256 to form an AES-256 key per contact pair.
- Every message body is AES-256-GCM with a fresh random 12-byte nonce.
- This is **not** the Signal protocol - there is no double ratchet, so
  the same pairwise key protects every message in the conversation (the
  per-message nonce keeps each encryption unique). Good enough for a
  private v1 among friends; not a replacement for Signal for high-risk
  use.

## v1 scope

- 1:1 text chats, conversation list, local history (SQLite)
- Invite screen: my code + QR, add contact by pasting a code
- In-app polling every ~12 s while the app is open (no FCM push)
- Settings: display name + relay URL

Not in v1: group chats, photos/media, voice, push notifications,
camera QR scanning (paste is the supported path).

## Run the relay

```sh
cd server
node server.js        # PORT env var, default 8787
```

Then set the relay URL in the app under Settings. Until a real relay is
deployed, the app still installs and works locally (identity, invites,
contacts, history) - messages just stay "queued".

See `server/README.md` for deploy notes.

## Build the app

GitHub Actions (`.github/workflows/android.yml`) builds the debug APK on
every push to `main`. Locally: `./gradlew assembleDebug` with JDK 17 and
Android SDK 36.
