# What Haydn can do, and what it can't yet

**Checked in the code on 28 December 2026.** What nobody has tried on real screens yet is in [UNTESTED.md](UNTESTED.md), the history of each part in [FEATURE-TRACKER.md](FEATURE-TRACKER.md).

## What the app does today

**Account**
- Only a display name. A username is optional, and people can also be found on other servers as `@name@server`
- 24 recovery words, or a backup file with a password or a passkey
- Profile picture, encrypted to contacts
- Screen lock with fingerprint, PIN, pattern or password
- Delete the account on all servers from inside the app

**Chats between two people**
- Invites that work once, as a link or QR code, and requests by username
- Text with bold, italic, code and links. Replies, reactions, edit, delete for everyone, forward, copy
- Up to 10 photos at once, words with a photo, photos that can be viewed once
- Photos, files up to 7 MB, voice notes up to 30 minutes at 1x, 1.5x and 2x, GIFs with favorites
- Files and voice notes straight from phone to phone while both are online
- Answer or mark as read from an alert. Alerts only show messages while the phone is unlocked, and a switch turns that off
- Typing indicator, on by default. Read receipts, on by default
- Notes to self, which stay on this phone
- Disappearing messages, mute, pin, mark as unread, block
- Search through all chats
- Security code to compare, and a warning when devices change
- Audio and video calls

**Groups**
- 2 to 8 people, with everything a chat has. Files always go over the servers
- Group calls, with up to 4 cameras at a time

**Spaces**
- Up to 100,000 members and 256 channels in categories. Text, announcement, voice and encrypted private channels
- Roles and permissions, channels for some roles only, slow mode
- Mentions, alerts per Space, pinned messages, search, reactions, photos, files, GIFs and voice notes
- Invites that end, kick, ban, timeout, reports, a log for moderators
- Icon, moving a Space to other servers, handing it to somebody else, backup servers

**Privacy and network**
- Post-quantum encryption for messages and files
- No Google service for alerts, no phone number, no tracking
- Hide the IP address from contacts, hide from Sia nodes, proxy or Tor for everything
- Two servers per chat, messages over Quilibrium, own servers
- Photos and videos lose hidden details before they are sent

## What the others have and Haydn doesn't

What the other apps have is mostly general knowledge, not checked one by one today. Sizes come from comparison sites, except Haydn's own.

| Missing in Haydn | Who has it | Planned |
| :--- | :--- | :--- |
| Add, remove or rename in a group, leave it | All six | Before launch, after the separate keys per chat |
| Groups with more than 8 people | All six. Signal 1,000, WhatsApp 1,024 | With one shared key per group, tested with simulated phones |
| Files over 7 MB | All six. Discord 20 MB, Signal 100 MB, WhatsApp and Telegram 2 GB | Not yet |
| Sending and playing videos in a chat | All six | Before launch, once videos are made smaller first. A small video can go as a file |
| iPhone | All six | After launch |
| Computer, tablet, second phone | All six in some form | The linked browser is built, and hidden at launch |
| Other languages than English | All six | Not yet |
| Search inside one chat, and a list of its photos and files | Most | Not yet |
| Previews of links | Most | Not yet. The phone of the sender would have to load the page |
| Folders or archive for chats | WhatsApp, Telegram, Signal | Not yet |
| Small window for a call, and sharing the screen | Signal, WhatsApp, Telegram, Discord | Screen sharing after launch |
| Polls, threads, events | Discord, partly WhatsApp and Telegram | After launch |
| Encrypted voice channels in communities | Discord | No, decided on 27 December 2026 |
| Stickers, own emoji, bots, stories | Telegram, Discord, partly the others | Bots and own emoji: no |
| A keyboard that doesn't learn from private chats | Signal | Not yet, a small change |
