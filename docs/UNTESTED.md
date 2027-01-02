# Not tested yet

What has not been checked by using the real app against the real servers. "Working" here means seen working on two emulators with a local relay and Space hub, by the tests in `mobile-tests/`. Tick an item when a test there covers it.

- **S**: the server side has an automated Rust test. The app has never been run against it end to end.
- **U**: only unit tests on the phone side.
- **N**: nothing covers it.

The tests run on a build that is shrunk like a release, because that alone broke starting, accepting contacts and calls once.

Already covered on two phones: setup, invites, text, reply, reaction, offline send, restart, photos, files, voice notes, audio and video calls, group chat, group call, Spaces (create, join, post, private vault, voice), usernames, restore from 24 words, disappearing messages, browser linking.

## App: chats
- [x] Decline and block a request, and an invite that was already used
- [x] An invite that expired
- [x] Verify a contact
- [x] The "Device changed" screen through to a replacement chat
- [x] Archive a chat, and start a new one with the same person
- [ ] **Delete chat**: gone after a start, in the search and on the servers, also when the other person writes and after a restore with the 24 words, and the two can start again. The same for a group, also without a connection (U)
- [x] Hide a message on this phone
- [x] Edit a message, and delete it for everybody: in a chat and in a group, also for a phone that was offline, and before it was sent
- [ ] The same for a message that is no longer loaded, and after a restore (U)
- [x] Older messages load by themselves in a long chat, and jumping to a search result
- [x] Read receipts: “Read” appears once the other person has the message on the screen, and for neither of the two when one turns them off
- [x] The question before a photo goes out without its location: only when it has one, and not any more after **Don’t show this again**
- [x] Setting up an account step by step, and going back
- [x] Change your display name, also for people who already have you
- [x] Ask somebody on another server by username (`@name@server`)
- [x] Change a username, and pick one that is taken
- [x] Remove a username
- [x] An account that can't be opened any more, without the recovery words: **Start over**
- [x] GIFs: search, favorites and sending
- [x] GIFs from the phone
- [x] GIFs from our own GIF server: search, favorites, and sending one that moves on both phones, live on the two rented servers (27 December 2026)
- [ ] GIFs from the keyboard (S for media)
- [x] A JPEG with a name that ends in `.gif` arrives as a photo
- [x] Open a chat, leave the app and let Android end it, come back: that chat or the inbox, never another chat
- [x] Open an invite, change the hello and turn the phone: both are still there. After the app locks, only the invite is (U)
- [x] The light setting on the main screens: chats, a chat, attaching, a Space and its channels, a video call
- [x] Changing between light and dark during a video call
- [ ] The light setting on the protected screens (no pictures possible on an emulator), and with wallpaper colors (S)
- [x] Turning the phone during account setup with an invite: what was typed stays, the account appears once and one request arrives
- [x] Turning the phone in a voice channel and in the sheets: nothing closes
- [x] Turning the phone in a video call: the call goes on and the picture is upright (N)
- [x] Turning the phone while a GIF from the phone is being sent: it is sent once
- [ ] Scrolling past the first GIFs with a real provider key (N)
- [x] Turning the phone while the file picker is open: the chosen file is offered in the same chat
- [x] Several GIFs of 4000 × 4000 pixels in one chat: they stand still, and the app stays open (N)
- [x] Changing the phone's time zone while a chat is open: its times follow within a minute
- [x] A photo over 7 MB
- [x] A photo with 5,000 pixels arrives with 4,096, one with 3,800 keeps them
- [x] A tap on a photo shows it full screen, in a chat and in a channel: a double tap makes it larger and small again, it can be moved, the close button and the back button leave it. One that its server lost says so
- [ ] Making a photo larger with two fingers, and the large photo with TalkBack (U for the numbers behind it)
- [x] Videos: made smaller, trimmed, with a picture, played in the chat, over 50 MB, and one that this phone can't open is refused with the reason (30 December 2026)
- [ ] Sending a video in HEVC, and a video in HDR. Emulators can't write HEVC and can't open these HDR videos, so this needs a real phone (N)
- [ ] A video whose picture takes long to make: it can be sent without the picture (U)
- [ ] Short notes at the bottom of the screen with larger letters: Android shows two lines of them at most (N; with normal letters they fit by calculation)
- [x] A file whose server copy expired
- [x] iPhone photos (HEIC)
- [x] Files close to 7 MB
- [x] Slow networks, and networks that drop again and again
- [x] A connection of only 64 and 32 kbit/s for both phones together: a message arrives after about 10 and 17 seconds. The emulator’s own slow network can’t be used for this: with several requests at once, it stops for many seconds
- [x] Opening the app while the servers take connections but don’t answer: the account stays open (N)
- [x] Servers that don’t answer about new accounts, vouchers, usernames, invites or backups, or refuse them: a new message shows within a few seconds of opening the app (30 December 2026)
- [x] Changing between Wi-Fi and mobile data
- [x] A disappearing timer reaching a phone that was offline past the deadline
- [x] Disappearing messages: text, a photo, a reply and a reaction, also in a group, are gone from both phones and stay gone
- [x] A chat left open without a connection past a message's deadline: the message goes from the screen
- [x] Many long messages waiting for somebody who then restores on a new phone: messages to others still go out (U)
- [x] Saving a file over an existing one while Haydn is closed: the existing file stays (U)
- [x] Answers and reactions to photos, files and voice notes, changing and taking back a reaction, and swiping to answer
- [x] Messages in Arabic, Hebrew and Japanese, with emoji, with one very long word and with 200 words
- [x] Empty files, damaged photos and very long file names, cancelling, and **Don’t show this again** for files
- [x] Starting a chat from the search, a username that nobody has, the filters, and an invite that was replaced or lost its end

## App: calls
- [x] Mute, speaker, and a short loss of network during a call
- [x] Camera off and on, switch camera
- [x] Calls with and without **Hide my IP address from contacts** (off from the start since 27 December 2026). The two emulators can’t reach each other directly, so without it the call falls back to the call server
- [x] The microphone, the camera or notifications refused, and allowed again
- [x] The caller’s side of a call that nobody answers
- [x] The call screens at 200% font size, on a small phone and on a tablet
- [ ] The call screens with a group call of many people (N)
- [x] An incoming call while the app is closed or the phone is locked
- [x] Decline and no answer
- [x] Busy, and losing the network mid-call
- [x] Group call with three people, and one of them leaving
- [ ] Group call with four to eight people, and five cameras at once (N)
- [x] Cameras on and off in a group call, in both directions
- [x] Declining on the lock screen while somebody else calls right after: the second call still rings and connects
- [x] Turning the phone while an answered call waits for the unlock (U)
- [x] A third person calling during a call on a locked phone: no second ringtone, the button still hangs up the first call, and the third rings once it is over (U)
- [x] Video call where one side turns the camera off and on, then both
- [x] Hanging up while the server doesn't answer, then calling again at once
- [x] A voice note that is being listened to before sending stops when the app goes to the background
- [x] Turning the phone while recording, reviewing or sending a voice note: it stays, and is sent once (N)
- [x] Record a voice note, then start a call or answer one, unlocked and from the lock screen: the note waits for review and the call has sound (U for the note)
- [x] Speaking in a voice channel of a Space with Haydn in the background and the phone locked, with “Stay connected” on and off
- [x] The microphone and the camera of a real phone: a voice note, an audio call and a video call with an emulator
- [ ] How a call sounds to people, and Bluetooth and wired headsets (N)

## App: groups
- [x] Three members who never met: everyone can read and write
- [x] Three members reacting and sharing files, and a member who was away while the others went on
- [x] The owner's phone is lost: the group becomes read only, and says why
- [ ] A locked phone in a group with one server down (U)

## App: account and safety
- [x] Backup file: export and import with a password
- [x] A backup file is only made with a password. One that needs a passkey is refused, with what to do instead (U)
- [x] Message backup on, off, and "erase from server"
- [x] Screen lock on open, with the fingerprint and with the PIN, a wrong finger, and the 30 second rule
- [x] The screen lock with a passkey: one fingerprint opens Haydn, turns the passkey on and turns it off, tried on a real phone
- [x] Messages that come in while Haydn is locked aren't marked as read, a call can still be answered, and a file chosen meanwhile isn't sent
- [x] A wrong password or a password typed differently for a key backup, and wrong network addresses, are refused and explained
- [x] A phone without a screen lock: Haydn works, says what needs one, and keeps the account when it gets one
- [ ] With the passkey and the app lock on, add a fingerprint to the phone: Haydn says why it stays locked, and the 24 words turn the passkey off
- [x] Restore an account with a username, then another person sends a request to that username
- [x] With the app lock on, choose a file for longer than 30 seconds: it is not sent (the test can’t see the short message that says so)
- [x] Turn the phone while “Save file” downloads and writes a large file: one whole file is saved (N)
- [x] Get a message on a locked phone, unlock it without opening Haydn: no second alert. The next message alerts again (U)
- [x] Glances at a locked phone don’t make it ask the server each time (`9-traffic`: 12 → 0 across 6 wake/sleep cycles)
- [x] An open invite is asked about rarely while the app is in the background (`9-traffic`: 4 → 0 in 5 minutes after a 3-minute wait)
- [x] Two phones on one account with a username: the first one signs it once more, then neither does again
- [x] Unsent text stays while switching chats and channels and turning the phone, and is gone after the app lock (U)
- [x] A restore that is cut off (app killed) while one of two servers is down (U)
- [x] One account on two phones that take turns adding contacts: a third phone then restores the contacts of both (U)
- [x] A restore with one of two servers off, then a second restore with both on: no contact is missing (U)
- [x] One account on two phones and two servers: each phone writes while it reaches only one of them. After a restore and a backup with both, all messages come back from either server, and hidden ones don't (U)
- [x] Restore an account that has a username: it appears again and is renewed (N)
- [x] Change the username while one of two servers is down, then bring it back: the new name stays (U)
- [x] Paste an invite and a greeting into the new account form, then restore instead: no request goes out. An invite opened from a link comes up after the restore (N)
- [x] Update a very old test version whose saved state still has the old format
- [x] Notifications and background sync while the app is closed
- [x] The same after the phone was restarted, without opening Haydn
- [x] What a locked phone shows: never who wrote or what, and the other person’s name in a call only when **Hide details when locked** is off
- [x] Confirming the 24 words, and entering them for a backup file afterwards, also with a wrong word
- [x] Battery use on a real phone: left on it in daily use, Haydn wasn’t in Android’s list of apps that use battery (seen by the owner, not measured)
- [x] Upgrading from the first version with existing chats, groups, a Space and a vault, first the servers and then the app
- [x] The security code in a chat's info is the same on both phones, and **The codes are the same** marks the person as checked
- [x] A Space handed over while **Delete account** is open: the phone asks again and deletes nothing before that (U)

- [x] Crash reports: an error in the app, in the background, no memory left, a crash in a library, a freeze, a crash at every start, no connection, a server without them, five a day, saying no, always, never, the shrunk app, dark mode and the largest text (28 December, Android 16; `9-crash-reports`)
- [ ] The same on Android 9, 10 and 11, where the system says less about why an app closed (U)
- [ ] The same with the real servers
- [x] Multi-page contact list (350+ contacts) saved and restored from the 24 words (`9-long-list`)
- [x] Single-server account deletion with a signed deletion note closing the contact's chat (`9-deletion-note`)
- [ ] Short 15-second phone uses signing username requests and backups ahead of time (U; `9-short-uses` failed on 2 January 2027 on Android 16: no `handles/inbox` request signed ahead was seen within 48 minutes on the locked phone, cause not known yet. Only the question before a backup, `GET backup/slots`, went out, and the backup test didn't run. Unit-tested in `ShortUsesTest`)

## App: network settings
- [x] Nothing goes around a proxy that is down
- [x] A SOCKS5 proxy that works: messages and files go through it, and nothing around it (a local one, not Tor)
- [x] Two servers, and one of them going down
- [x] A normal build shows no **Linked devices** in the settings (U)
- [ ] All servers of a phone gone: **App updates** offers to ask the spare server directly (U). Needs real HTTPS servers: with local addresses the app always asks directly
- [x] A Space link whose first server is down: the app asks the two others in the link (U)
- [x] A locked phone in deep sleep gets a message and a call at once
- [ ] A locked phone uses little mobile data overnight (N)
- [x] A chat goes on after a server lost several hundred of its messages, more than the SDK looks for by itself
- [x] A chat on two servers: each of them going down and coming back, and turning it off and on
- [x] A locked phone hearing about a message while the chat's first server is down (N)
- [x] A server restored from a backup, with the phones going on
- [x] The same with an account that linked and removed a browser since that backup, and no other server
- [x] Everything through a forwarding server that can't read the requests, without ever going around it
- [x] The same over real HTTPS between two real servers: accounts, chats, files, groups and calls on two emulators (27 December 2026)
- [ ] Server attestation check in the app (S)

## Spaces
- [ ] Every Space knows a person under another account and, if they want, another name. Creating a Space is cut off, and it is there once (U)
- [ ] A ban that also ends all invites, on both servers, and somebody who comes back with a new account (S)
- [ ] After a restore, Spaces open over some hours or at once with “Open all now”, also with one server off. The Haydn Space is joined hours after the setup, or with “Join now” (U)
- [ ] After a start or a new network, Haydn asks the servers of Spaces 1 to 15 minutes later, and at once when Spaces are opened (U)
- [x] Edit, delete, pin, reply and react
- [x] Create, rename and delete channels, and slow mode
- [x] New public and voice channels, also a voice channel that is deleted while people are in it, and a post that slow mode refused
- [x] Copying a Space to its backup hub and signing its settings by hand
- [x] Roles, kick, ban, unban, leave, new invite code
- [x] What a member without a role, a moderator and somebody with only “Manage channels”, “Moderate members” or “Manage messages” can and can’t do, and that permissions that are taken away are gone at once, also in an open sheet
- [x] Three people: a moderator deletes a post, kicks, bans and moves somebody off the stage, but can do nothing to the owner or with roles
- [x] Changing and deleting a role, a channel's topic above its posts, and who may post in a channel
- [x] Older posts, and transferring a Space to another owner
- [x] Transferring a Space with two hubs (S)
- [x] Transferring a Space while the first server is off: the old owner tells it once it is back, and the new owner brings the proof if the old one is offline
- [x] Stage channels: moved on and off the stage by a moderator
- [x] Unread counts
- [x] Unread counts of Spaces that aren't open (U)
- [x] A private vault with three or more people (N)
- [x] The app closed while a private vault is being made: there is one group, and the channel uses it (N)
- [x] A voice channel that somebody joins after more than ten minutes, through the relay only (U)
- [x] Removing a hub while the Space's main hub has a damaged channel: the removed hub keeps its copy until the main one has everything. The owner can also move the Space to another hub
- [x] Two hubs of a Space failing in a row: what you wrote on the second and third is there once the first is back (U)
- [x] Sending a message while a full sync waits for a slow server: it goes out at once (N)
- [x] A restored Space whose server is gone: "Try again" and "Remove from this phone" under **Add** (U)
- [x] A chat of 800 messages: read back to the first one, searched, and all there after a restore. Also on the real servers, like the next one
- [x] A chat of 1,000 messages with a gap, because a stored piece could not be read for a while: "Load older messages" at the gap fills it
- [x] A copied post without its author's signature says "Not signed by the author"
- [x] Space creation codes when a server is set to `invited`: refused without a code, single-use code creates one Space, joining needs no code (`9-space-codes`)
- [x] Banning a Space member who is in a private vault shows the notice to the vault maker and removes them from the vault (`9-banned-in-vault`)

## Linked browser
Not in the first version, so none of this holds up the launch.
- [ ] Firefox and Safari, and a browser on another computer over HTTPS (N; tested in Chromium on the same computer)
- [x] Two tabs, and unlinking from the browser
- [x] Two linked browsers at once (N)
- [x] Haydn in the background with "Stay connected": the browser goes on. Phone locked or Haydn closed: the browser says that it can't reach the phone, and what was written meanwhile arrives once afterwards

## Relay (`haydn-relay`)
- [ ] Running for days with real use: cleanup, storage limits, memory (N)
- [x] A busy evening on two rented servers, with the people played by the other one over TLS (27 December 2026). 5,000 people get answers in 20 ms once Caddy keeps its connections. The numbers are in STORAGE-AND-COSTS.md of haydn-nodes
- [ ] Real HTTPS behind a proxy, with real phones over mobile data (N)
- [x] TURN server reached from outside this computer: calls on two emulators through each of the two rented servers, over UDP, and once over TCP while UDP was blocked (27 December 2026)
- [ ] Attestation on real protected hardware: Nitro, SEV-SNP or TDX (N; only a sample document is tested)
- [x] GIF search and pictures from our own GIF server, on both rented servers. Nobody else can use it through them (27 December 2026)

## Space hub (`haydn-space-node`)
- [x] Search among 400,000 messages of one channel: 2 to 29 milliseconds in the index on this computer
- [x] Search in a Space with four channels of 100,000 messages: results after about a second, also for the newest messages when the memory for words is full
- [x] The same on a rented server, only the index: 5 to 96 milliseconds (27 December 2026)
- [x] Two running hubs copying a Space, and phones switching when one goes down and back when it returns
- [x] Members or settings changed on both hubs while they were apart (N)
- [x] Copied messages stay the same, and a new owner takes over on every hub (S)
- [ ] Large voice rooms through the LiveKit sidecar (S for tokens only). The app has no client for it yet, so `voice` stays off on the servers: with it on, no voice channel there has any sound
- [x] Kicked or banned while in a voice channel: the phone leaves it at the next reconnect, and the microphone notification goes away
- [x] In a voice channel, the microphone button of a chat only says to leave the channel first
- [x] A raised hand is up again after the network was gone for a moment
- [x] A post sent while the phone goes back to the main hub arrives there once (U for each step)
- [x] A post written without a network is sent once, also after Haydn was closed
- [x] A profile picture: a contact sees it, after a restart too, until it is removed. In a Space only after turning it on there
- [x] In a group, only contacts see a new profile picture, and everybody sees a new name
- [ ] A profile picture in calls with somebody who is no contact
- [x] Another name and an icon for a Space, channels in another order and under categories
- [ ] The same on a backup hub (S)
- [x] How long files stay in a channel: longer at once, shorter only after 24 hours, with undo. Only admins make it shorter, and the log says who did
- [x] A full Space: the busiest channel gives its oldest files first, a quiet one keeps its own, and GIFs don't push out photos
- [x] New members who have to wait before they send photos: words go at once, the photo after the setting is off
- [x] Too many files in one day: whoever sent them is refused until tomorrow, words still go, the admins get a notification, and the log says where and from whom. For this the messages were made two days older on the test hub
- [x] A ban that takes that person's files with it, but not the pinned ones
- [ ] The shorter time starting for real after 24 hours, seen on a phone (S)
- [x] A channel for one role: hidden without it, open with it, gone when it is taken away, and open for everybody again
- [x] A timeout: reading works, posting says for how long, and ending it. A reported message that a moderator deletes, and the log
- [x] An invite that ends: made and taken back. Joining with one, and with one that is used up (S)
- [x] Several Spaces keep their names, channels, unread counts and drafts apart
- [x] A vault deleted and made again with the same name and other people: the earlier member can't write to the new one's group, and the new one is offered its own (U)
- [x] A vault renamed while an invited phone is offline: that phone is still offered its group (U)
- [x] A call declined on the lock screen, unlocked at once or minutes later: no missed call
- [x] A voice note whose sending fails after the chat was closed or the app locked is still there to try again
- [ ] Publishing Space records to Quilibrium. Never sent: this needs your approval first (S for the encoding)

## Messages over Quilibrium
On three private nodes on one Mac, with the real node software.
- [x] One person alone changes nothing. When both turn it on, the chat moves, and back when one turns it off
- [x] One copy goes to our node, the other to somebody else's
- [x] Texts, a long one, a photo, a reply, a reaction, a group, and calls in such a chat
- [x] No Haydn server answers, also after a restart of the app
- [x] Any one node stops answering, or all of them: then the servers carry the messages
- [x] A phone that was offline, and one that is locked
- [x] A locked phone hears of a message from the nodes while no Haydn server answers, and stays quiet for a reaction (28 December 2026)
- [x] Audio and video calls while no Haydn server answers, with a local server that tells phones their address
- [x] The first call right after the servers stopped, and a call with a hidden address that ends by itself when no server for calls answers
- [ ] The same over the mobile networks of two real phones, where a direct call may not be possible at all
- [x] A chat moves to other nodes when its own are no longer known (U)
- [x] One person turns it off while the other phone is away: what lies on the nodes goes to the servers too, before the nodes forget it
- [x] With a SOCKS5 proxy, no connection goes around it (U)
- [x] A new chat is set up over nodes, goes on over the servers when one turns it off, and is set up by the servers if every node stops answering in the middle
- [x] A chat that began with a username is set up over nodes
- [x] Somebody loses a phone and restores the account while a contact's servers are all down: the contact hears it from the nodes, and sending pauses
- [ ] A phone that was away for more than 7 days (U, with a moved clock)
- [ ] Battery and data of a phone that uses it all day
- [x] Around midnight, when each chat gets another inbox, and after days asleep (U). At most 120 messages an hour to a node, the rest over the servers (U)
- [x] Reactions, and that a message was read, reach a chat that is open on the other phone. No server announces those
- [x] Nodes from a signed list, in a test app made with the release script (27 December 2026)
- [ ] The same in a released app, with the list that three people signed
- [x] The public network, a small test: two phones with throwaway accounts, straight to three public nodes, with the owner's approval (27 December 2026). Texts both ways, a phone that was away, and back to the servers
- [ ] The public network for days, with many chats and with nodes that come and go. It needs the owner's approval first

## Installing a node (`haydn-node` and Space hub packages)
- [x] `Dockerfile`, `docker-compose.yml` and `harden.sh` on real Linux servers, Debian 13 and Ubuntu 24.04, with a restart (27 December 2026)
- [x] Getting a real server back from the encrypted copy on the other one: all rows and the Space were there again after 2 seconds (27 December 2026)
- [ ] `Dockerfile.tee`, `setup.sh`, `update.sh` and `move.sh` on a real Linux server (their steps are tested with stand-ins for Docker and SSH)
- [x] Files on the real Sia network, put there by the servers (27 December 2026)
- [ ] Backups on the real Sia network, and `setup.sh sia` with the real s3d (S, with stand-ins)
- [x] Backups that go to several other servers, each of which is enough to restore from (S)
- [ ] The same on real servers. It needs a third one
- [x] Upgrading a relay that already has data: from database format 2 to 7, with every row still there
- [x] Upgrading a Space server that already has data

## Devices
- [x] A real phone with Android 17: account from an invite in about 6 seconds, messages, reactions, a restart, a voice note and calls. Built like a release: a debug build takes over a minute for the account where Android only interprets it
- [ ] Phones of other makers (N)
- [x] Large text, a small phone and a tablet both ways, set on an emulator
- [x] A phone that is folded and unfolded (the screen changes on an emulator): unsent text, a video call, a voice note, a Space and an open sheet stay
- [x] A phone set to Arabic: the screens are mirrored
- [x] "Do not disturb": messages and calls arrive without a sound
- [x] TalkBack on an emulator, only with its swipes and what it says: setup, chats, a group, a call, sheets, message options, a channel and settings. It says who wrote a message and reads new ones out
- [x] Android 9 (the oldest that Haydn supports) on an emulator: everything that depends on the version, also with Haydn closed and the phone locked
- [x] Android 10 and 11 on an emulator, the same tests and chats over Quilibrium. Found there: after a restore from the 24 words, no phone before Android 15 could renew the username
- [x] GIFs while GifCities doesn't answer: the built-in ones are shown after 6 seconds
- [x] Android 12 on an emulator. Before Android 15 it makes no protected keys without a screen lock, and erases them when the lock is removed: Haydn asks for a lock first, says what happened, and the 24 words bring the account back
- [x] A call declined on the lock screen while the two phones' clocks differ by some seconds
- [x] Android 13, 14 and 15 on an emulator, the same tests
- [ ] A real foldable phone (N)
- [ ] 64-bit Intel Android (N; only arm64 is built)
- [ ] iPhone: not started
