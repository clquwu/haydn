# Not tested yet

What has not been checked by using the real app against the real servers. "Working" here means seen working on two emulators with a local relay and Space hub, by the tests in `mobile-tests/`. Tick an item when a test there covers it.

- **S**: the server side has an automated Rust test. The app has never been run against it end to end.
- **U**: only unit tests on the phone side.
- **N**: nothing covers it.

Already covered on two phones: setup, invites, text, reply, reaction, offline send, restart, photos, files, voice notes, audio and video calls, group chat, group call, Spaces (create, join, post, private vault, voice), usernames, restore from 24 words, disappearing messages, browser linking.

## App: chats
- [ ] Decline and block a request, and an invite that expired or was already used (S)
- [ ] Verify a contact, and the "Device changed" screen through to a replacement chat (U)
- [ ] Archive a chat, and start a new one with the same person (N)
- [ ] Hide a message on this phone (U)
- [ ] Load older messages in a long chat, and jump to a search result (U)
- [ ] Change display name, and see it on the other phone (N)
- [ ] Change or remove a username, and pick one that is taken (S)
- [x] GIFs: search, favorites and sending
- [ ] GIFs: from the phone and from the keyboard (S for media)
- [ ] Photos in HEIC, files close to 7 MB, and a file whose server copy expired after 7 days (N)
- [ ] Slow, lossy or changing networks (N)
- [ ] A disappearing timer reaching a phone that was offline past the deadline (U)

## App: calls
- [ ] Mute, speaker, camera off and on, switch camera (N; the buttons are only seen on screen)
- [ ] The new call screens at 200% font size, and with a group call of many people (N)
- [x] An incoming call while the app is closed or the phone is locked
- [x] Decline and no answer
- [ ] Busy, and losing the network mid-call (N)
- [x] Group call with three people, and one of them leaving
- [ ] Group call with four to eight people (N)
- [ ] Real microphones and cameras, Bluetooth and wired headsets (N)

## App: groups of 3 to 8
- [x] Three members who never met: everyone can read and write
- [ ] Three or more members reacting and sharing files, and a member who stays offline for days while the others connect (N)
- [ ] The owner's phone is lost: the group must become read only (U)

## App: account and safety
- [x] Backup file: export and import with a password
- [ ] Backup file with a passkey (U)
- [ ] Message backup on, off, and "erase from server" (S)
- [ ] Fingerprint lock on open, the 30 second rule, and the second passkey step (U)
- [x] Notifications and background sync while the app is closed
- [ ] Battery use of "Stay connected" on a real phone (N)
- [ ] Upgrading from an older version with existing chats (N)

## App: network settings
- [ ] SOCKS5 or Tor proxy (N)
- [ ] Two servers: hiding the IP address through both, and one of them going down (S)
- [ ] Server attestation check in the app (S)

## Spaces
- [x] Edit, delete, pin, reply and react
- [x] Create, rename and delete channels, and slow mode
- [x] Roles, kick, ban, unban, leave, new invite code
- [ ] Older posts, and transferring a Space to another owner, also with two hubs (S)
- [ ] Stage channels: speaker, listener, raise hand, muted by a moderator (S)
- [ ] Unread counts and reconnecting after the hub restarts (N)
- [ ] A private vault with three or more people (N)

## Linked browser
- [ ] Firefox and Safari, and a browser on another computer over HTTPS (N; tested in Chromium on the same computer)
- [ ] Two linked browsers at once, and two tabs (N)
- [ ] Unlink from the browser side (N)
- [ ] The phone in the background or asleep: the browser stops updating by design (N)

## Relay (`haydn-relay`)
- [ ] Running for days with real use: cleanup, storage limits, memory (N)
- [ ] Real HTTPS behind a proxy, with real phones over mobile data (N)
- [ ] TURN server reached from outside this computer (N)
- [ ] Attestation on real protected hardware: Nitro, SEV-SNP or TDX (N; only a sample document is tested)
- [ ] GIF search with a real provider key (N)

## Space hub (`haydn-space-node`)
- [ ] Search in a Space with many channels and hundreds of thousands of messages (S for 5,000 messages in one channel)
- [x] Two running hubs copying a Space, and phones switching when one goes down and back when it returns
- [ ] Members or settings changed on both hubs while they were apart (N)
- [ ] Messages copied between hubs lose their "Signed by author" label (known, not fixed)
- [ ] Large voice rooms through the LiveKit sidecar (S for tokens only)
- [ ] Publishing Space records to Quilibrium. Never sent: this needs your approval first (S for the encoding)

## Installing a node (`haydn-node` and Space hub packages)
- [ ] `Dockerfile`, `Dockerfile.tee`, `docker-compose.yml`, systemd units and the reproducible build script (N)
- [ ] Upgrading a server that already has data (N)

## Devices
- [ ] A real phone of any kind (N)
- [ ] Older Android versions, tablets, foldables, large text, TalkBack (N)
- [ ] 64-bit Intel Android (N; only arm64 is built)
- [ ] iPhone: not started
