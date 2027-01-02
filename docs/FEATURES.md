# What Haydn can do, and what it can't yet

**Checked in the code on 28 December 2026.** What nobody has tried on real screens yet is in [UNTESTED.md](UNTESTED.md), the history of each part in [FEATURE-TRACKER.md](FEATURE-TRACKER.md).

## What the app does today

**Account**
- Only a display name. A username is optional, and people can also be found on other servers as `@name@server`
- 24 recovery words, or a backup file with a password
- After a restore, chats and groups go on by themselves within hours, or days if you only use your phone for seconds at a time, with the messages from before. Private channels of Spaces can only be read then
- Profile picture, encrypted to contacts
- Screen lock with fingerprint, PIN, pattern or password. Offered once at the end of setup
- Ask all servers to delete the account, from inside the app

**Chats between two people**
- Invites that work once within 7 days, as a link or QR code. You see which ones are open and can take them back
- Requests by username
- Text with bold, italic, code and links. Replies, reactions, edit, delete for everyone, forward, copy
- Up to 10 photos at once, words with a photo, photos that can be viewed once
- Photos up to 4,096 pixels and videos in 1080p, both made smaller so that you hardly see it, or in original quality
- Photos get sharper while they load. On mobile data only the beginning comes from the servers until you open one
- Files up to 2 GB (over 50 MB only while both are online), voice notes up to 30 minutes at 1x, 1.5x and 2x, GIFs with favorites
- Files and voice notes straight from phone to phone while both are online. On mobile data, files over 2 MB wait until you open them
- After a broken connection, sending and loading go on where they stopped. What nobody opened stops when Wi-Fi ends, and goes on when it's back
- When the servers lose a photo or file, the phone of the sender sends it again by itself: "Getting this photo again…"
- Answer or mark as read from an alert. Alerts only show messages while the phone is unlocked, and a switch turns that off
- Typing indicator, on by default. Read receipts, on by default
- Notes to self. They are sent to nobody. With message backup on, their text is in your encrypted backup. Photos, files and voice notes in them stay on this phone
- Disappearing messages, mute, pin, mark as unread, block
- Delete a chat, a group or all notes: here at once and in the backup usually within 8 hours. What you sent still arrives, and the others keep what they have
- When a server loses a message, the phones notice and send it again. If that fails, the chat says so
- Search through all chats
- Security code to compare. It proves the account, not the phone, so a new phone counts as not checked and the chat says so
- Audio and video calls

**Groups**
- 2 to 250 people with one shared key, and everything a chat has. Files always go over the servers, up to 50 MB. Lost ones over 7 MB aren't sent again
- Whoever made the group adds, removes and renames. Everybody can leave
- Calls for up to 8 of its members, with up to 4 cameras at a time

**Spaces**
- Up to 100,000 members and 256 channels in categories. Text, announcement, voice and encrypted private channels
- Roles and permissions, channels for some roles only, slow mode
- Mentions, alerts per Space (after a start or a change of network they can come up to 15 minutes later), pinned messages, search, reactions, photos, videos and files up to 20 MB, GIFs and voice notes
- Invites that end, kick, ban (also with their files, and with a new invite link), timeout, reports, a log for moderators
- A ban doesn't reach into private vaults. If whoever made one is a moderator there, they get a line in it with the name, and remove the person there. Whoever leaves the Space leaves its vaults too
- Each channel says how long its files stay, from a day to forever. New members can be asked to wait before they send files
- Whoever runs a server of a Space can read it, except private vaults, and change it, see [PRIVACY](PRIVACY.md#spaces). With several servers, one alone can't end a Space
- Icon, moving a Space to other servers, handing it to somebody else, backup servers
- Whoever runs a server of their own decides who can create Spaces on it: only they, people they give a code, or everybody. On our servers everybody can

**Privacy and network**
- Post-quantum encryption for messages and files
- No Google service for alerts, no phone number, no tracking
- Hide the IP address from contacts, proxy or Tor for everything
- For each chat, an account of its own, so that servers aren't told who chats with whom. They could still work it out, see [PRIVACY](PRIVACY.md#who-chats-with-whom)
- For each Space, an account and, if you like, a name of its own, so that nobody can tell from it that two Spaces have the same member. A server with several of yours could still guess, see [PRIVACY](PRIVACY.md#spaces)
- Two servers per chat, messages over Quilibrium, own servers
- Photos and videos lose hidden details before they are sent
- After a crash, a question whether to send a report, which only goes to Haydn's own server

## What the others have and Haydn doesn't

What the other apps have is mostly general knowledge, not checked one by one today. Sizes come from comparison sites, except Haydn's own.

| Missing in Haydn | Who has it | Planned |
| :--- | :--- | :--- |
| Groups with more than 250 people | All six. Signal 1,000, WhatsApp 1,024 | Not yet |
| Several people who can add and remove in a group | All six | Not yet. Only the phone of its maker can |
| Files over 50 MB while the other phone is off | WhatsApp and Telegram 2 GB, Signal 100 MB | Not yet |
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
