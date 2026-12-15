# MoKu 🔐

Private chat app for two phones. No account, no phone number, **no database**,
₹0 running cost.

## How it works

- On first open, the phone creates a secret key that never leaves the device.
  Your **MoKu code** (`XXXX-XXXX-XXXX-XXXX`) is derived from that key, so every
  install gets its own separate code and nobody can impersonate it.
- Share your code with one person. They enter it in their MoKu app, you get a
  chat request, you tap **Accept** — and the private chat opens. Nobody else
  can join that chat.
- Text, photos, videos, voice messages, audio, stickers, GIFs and files are
  **end-to-end encrypted** (ECDH P-256 + AES-GCM) before they leave the phone.
  Only the two phones in the chat can read them.
- Encrypted bytes travel through free public MQTT relays (several at once, for
  reliability). Relays see only unreadable ciphertext and hashed topic names —
  never message content, names or codes — and store nothing.
- There is no server and no database of ours. Chat history lives only inside
  the app on each phone. **Offline delivery works:** each phone holds a
  persistent relay session, so encrypted messages sent while a phone is
  offline wait in the relay queue (unreadable ciphertext) and deliver when
  MoKu reconnects. The sender also keeps a copy in its outbox and re-sends
  until the other phone confirms delivery, so messages are not lost.
- Home screen is the chats list only; invite code, add-by-code and all
  settings live in the Settings tab. Photos and videos can be multi-selected
  and sent together. Long-press a message for reactions, reply, copy, delete.
- WhatsApp-style ticks: single grey = sent, double grey = delivered to the
  other phone, **blue double only when they actually open and view the chat**.
  Read receipts can be turned off in Settings (then neither side sees blue
  ticks, like WhatsApp).
- Notifications on/off in Settings. With the v1.2 APK, a native background
  listener posts a sound notification when a message arrives while the app
  is closed (it cannot read messages — they stay end-to-end encrypted).
  If the phone itself is offline or off, the notification arrives when
  connectivity returns, same as WhatsApp.
- WhatsApp-style chat: encryption notice, last seen, swipe-to-reply,
  reactions, forward, star, edit (15 min), delete for everyone, message
  info, search in chat, mute, block, clear chat, export chat, disappearing
  messages (24h/7d/90d), location sharing, chat wallpaper, and
  **voice/video calls** (WebRTC; both phones online, some strict networks
  may block direct calls since there is no paid TURN server).
- **WhatsApp stickers import:** sticker panel → "Import WhatsApp stickers"
  → pick the WhatsApp Stickers folder once → all stickers appear under
  "My stickers" and send exactly like WhatsApp. Long-press any sticker/
  image/GIF in chat to save it as a sticker. (WhatsApp's private in-app
  packs cannot be read by other apps on Android; the Media folder holds
  all received/saved stickers.)
- Stickers render exactly like WhatsApp: transparent, no bubble/background.
  Media shows instantly on the sender side, chunks are large and sent in
  parallel, receivers assemble in memory and see a thumbnail + % while
  downloading.
- Notifications fire ONLY for real messages, chat requests and calls.
  Typing/delivered/seen/reaction/profile control signals carry no
  `notify` flag and never raise a notification; own messages are skipped.
- Notifications are grouped per chat like WhatsApp: one entry per person
  with the latest message lines and a count; opening the chat clears it.
- **Automatic updates — never reinstall:** the app checks every 15 seconds
  while open. Feature/UI changes (bundle) apply silently inside the app.
  Even native changes self-update: the app downloads the new APK from
  `app-updates/moku.apk.b64` itself and opens the Android installer — the
  only tap left is Android's own Install confirmation, which no app can
  skip. It never interrupts typing, recording or a call.

## In-app auto update

Same model as the Shaalix student app. The APK is a small native shell; the
whole app is one HTML bundle (`app/src/main/assets/bundle.html`).

- `app-updates/version.json` in this repo announces the latest bundle version
  and its SHA-256.
- The installed app checks it on start. If a newer version exists, a
  **"New version available — Update"** banner appears inside the app.
- Tapping Update downloads `app-updates/bundle.html`, verifies the SHA-256,
  saves it inside the app and reloads. All changes apply immediately —
  **no reinstall, no new APK**.
- To publish an update: edit the bundle, bump `BUNDLE_VERSION` inside it,
  copy it to `app-updates/bundle.html`, update `app-updates/version.json`
  (version + sha256), and push. A new APK is only needed if the native
  shell itself changes.

## Build the APK

Requires JDK 17 + Android SDK (build-tools 35, platform android-35):

```bash
./build-apk.sh   # produces MoKu-v1.7.apk
```

The signing keystore is generated locally at `tools/certs/moku.keystore`
on first build and must **never be committed** (it is git-ignored). Keep the
same keystore for every future APK so updates install over the old app.

Install the APK directly on both Android phones (allow "install unknown
apps" when Android asks). No Play Store, no fees.

## Honest limits

- Offline messages wait as unreadable ciphertext in free relay queues until
  the other phone reconnects. Relay queue retention is best-effort (public
  relays may expire very old queued messages); the sender outbox re-send is
  the second safety net.
- Android only for now. iPhone background rules do not allow this zero-cost
  design to run reliably.
- Very large videos are slow; MoKu caps files at 25 MB.
- Free public relays are best-effort. MoKu connects to several at once and
  sends on all of them, so one relay being down does not break chat.
  Relays can see connection timing/metadata, never content.

## Tests

```bash
node tests/core.test.mjs
```

Covers code format, chunking, version comparison, the MQTT packet codec and
the ECDH + AES-GCM encryption roundtrip (including that a third party
cannot decrypt).

## Project layout

```
app/src/main/assets/bundle.html   the whole app (UI + crypto + transport)
app/src/main/java/in/brandique/moku/
  MainActivity.java               WebView shell + OTA bundle loader + bridge
  KeepAliveService.java           foreground service so messages arrive
app/src/main/AndroidManifest.xml
app-updates/bundle.html           latest bundle served to installed apps
app-updates/version.json          latest version + SHA-256 for auto update
build-apk.sh                      Gradle-free APK build
tests/core.test.mjs               core unit tests
```

Built by BrandiQue Web Solutions.
