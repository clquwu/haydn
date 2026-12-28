# What Haydn knows about you

**Updated:** 28 December 2026. Written by the people who build Haydn. No lawyer has reviewed it, and no independent expert has checked the app or its encryption yet.

## In short

- Nobody but the people in a private chat can read it: not us, and not the servers. That goes for messages, photos, files, voice notes and calls.
- **When you find somebody by username, the servers say whose account it is.** A dishonest server could name its own account and sit between you. To be sure, compare the security code in the chat's info with the one on the other phone when you meet. An invite link that reaches you unchanged doesn't have this weakness.
- **The first time, you trust the website that you get the app from.** Whoever breaks into it could offer another app. To be sure, [check your download](../README.md#check-your-download). After that, Android only accepts updates signed by us.
- There is no phone number, email address, advertising or tracking in Haydn. The app sends us no statistics and no crash reports.
- Servers do learn **who chats with whom, and when**. We don't hide that today.
- **Read receipts are on** until you turn them off. In a chat with one person, you both see when messages are read. They are encrypted, but a server sees that your phone sent something and may guess what it was.
- **Typing is shown** until you turn off **Typing indicator**. In a chat with one person who wrote or read something in the last few minutes, their phone sees that you're writing. It is encrypted and not kept, but it is one more small message that a server or node sees.
- **A photo to view once** can be opened one time, and is then deleted from both phones. The app stops screenshots of it. It can't stop somebody from photographing the screen with another phone.
- **Note to self** sends nothing to anyone. With message backup on, the text is backed up, encrypted like your messages. Photos, files and voice notes in it stay on this phone only, and are lost with it.
- **Your IP address and your account can still be linked** as long as the same people run all the servers. Today we run all of Haydn's own servers: one in Austria, rented from **netcup**, and one in Germany, rented from **IONOS**. Both companies see which addresses connect to their machines, like any provider. Whoever has the machine itself could also get at what the servers can read.

## What a server stores

| What | Can the server read it? | How long |
| :--- | :--- | :--- |
| Your account number and the public keys of your devices | Yes | As long as the account exists |
| Your public username, if you choose one. Your display name isn't shown with it | Yes, and so can anybody who types it | Until you remove it. The server notes the username for about 10 days more, or as long as it has a backup from before, so that a restored backup doesn't bring it back. The same goes for people you block |
| Whom you blocked after they asked by username, so that nothing more from them reaches you. Not whom you blocked in a chat, unless they ask by username later | Yes | Until you unblock them, or one of the accounts is deleted |
| Which accounts are in a chat together, when messages pass, and when a call starts and ends | Yes | As long as the chat exists |
| Private messages | No | At least 14 days, then deleted once they aren't needed any more. Each chat is on two servers, unless that is turned off. In each chat, the person who accepted the request decides this for both |
| Photos, files and voice notes that didn't go straight from phone to phone | No, only their size | 7 days, or what the server's operator has set |
| Invites and requests to chat | Which account sent them and when, not the name or text | Up to 30 days. One that is accepted late can stay for about 60 days, or longer if the answer is sent again |
| Message backup. It's on unless you turn it off | No | Until you turn it off, or a year after your account was last used. When it's full, the oldest messages go first, and the backup settings say so. A server that can't be reached when you turn it off deletes it later |
| Your contact list for restoring your account | No | As long as the account exists |
| The number of a deleted account or Space, or of a chat that was closed, and nothing else about it | Yes | For good, so that an old phone or a backup can't bring it back |

Servers keep encrypted backups of all this for about 8 days, and of message backups a day longer. If no newer backup could be made, the last one stays. Before an update or a restore, a server also keeps a copy of its data on its own disk for up to 7 days.

**Files are also kept on Sia**, a storage network of many independent hosts, usually about 15 minutes after they were sent. That way another server can still find them when one is down. They are encrypted before they leave your phone.

- **A host on Sia sees** pieces of large blocks, each made of many files together, and the address of our server. It can't tell whose files they are, how many, or what is in them.
- **Phones can load files straight from those hosts.** Then the hosts a phone asks see its IP address and which pieces it takes. They don't see who asks or what is in the pieces. A host that also knows which block a file is in could tell that two addresses loaded the same file. Our server only knows that the phone asked where the file is. *Our servers don't offer this yet, so today every file comes through them.*
- **"Hide from Sia nodes"** in the settings turns that off. It is off unless you turn it on. Files then only come through our servers. If they don't send one, the app asks before it goes to the hosts. With a proxy, files always come through our servers.
- Our servers keep the list of what lies on Sia themselves, with the size and time of each file.
- When a file is deleted, nobody can find it any more. Its encrypted pieces disappear from the hosts with the last file of its block. That can take as long as files are kept, usually 7 days.

**Servers don't keep a log of requests or IP addresses.** While a request is being answered, a server has to know the address it came from. Its firewall also counts new connections per address for a short time, to stop attacks. The server also counts open downloads, waiting questions, new accounts, GIF requests and linking attempts per address, only in memory.

## Your IP address

- With two or more servers, the app never contacts one directly for messages and files. (Calls and Spaces are different, see below.) One server sees your IP address but can't open the request. The other one opens it but doesn't see your address. The first one does see when an answer comes back, so it can guess when you get something, but not what or from whom. **If the same people run both, they could put the two together.** This only protects you fully once somebody independent runs one of them. If none of your other servers answers, another server from Haydn's signed list, or Haydn's spare server, passes the request on in the same way.
- To do that, the phone needs each server's key. Servers on Haydn's signed list have theirs in it. For any other server that you add, the phone asks that server itself once, unless two of your other servers name the same key. It then sees your IP address, but not your account. If you enter a gateway under **Network privacy**, that one server tells the phone the keys of servers that aren't on the list, so choose one you trust.
- With only one server, that server sees your IP address.
- Once a day the app asks your servers, and Haydn's spare server through them, for updates and the signed list of servers. If none of your servers answers, you can choose under **App updates** to ask the spare server directly. It then sees your IP address, but not your account.
- With a proxy such as Tor, the servers see the proxy's address. Everything the app sends goes through it, calls and voice channels too: these then only run over a call server, so contacts don't see your IP address either. If the proxy doesn't answer, nothing goes around it.
- **A linked browser contacts one server directly.** (The first version of the app can't link one yet.) That server sees the computer's IP address together with your account number, even if your phone uses two servers or a proxy. To hide it, use a VPN or Tor on the computer too.
- **The page that shows your chats in a browser comes from a website.** Whoever runs that website, or breaks into it, could change the page and read your chats there. The app on your phone doesn't have this weakness.
- If you remove a browser that is offline, the chats on its screen stay readable there until it's online again or the tab is closed. The same is true if its server holds the news back.
- **People in your calls and voice channels can see your IP address**, because calls connect directly when they can. In a voice channel of a public Space these can be strangers. To prevent that, turn on **Hide my IP address from contacts**. It is off at first. Calls then go through a call server, which can't listen. Messages never show your address to contacts.
- **Files and voice notes can show your IP address to a contact too.** In a chat between two people they go straight from phone to phone while both phones are unlocked and connected. The servers then never have the file, and only hear that messages passed. Your phone answers by itself, without asking you, so a contact can learn your IP address while Haydn is running. Only people you accepted can do that, never somebody in a group or a Space alone. **Hide my IP address from contacts** or a proxy turns it off, and files then go over the servers. If the other phone doesn't answer, they do too. In a chat over Quilibrium this also works while none of our servers answers.
- A file that went straight from phone to phone is only on those two phones. Nobody can load it again from a server, for example after you restore your account on a new phone.
- **During a call, one server can link your IP address and your account.** The app contacts the call server directly. It runs on one of your chat's servers, which also knows which account asked for it. It sees the addresses and the amount of data.
- **While none of Haydn's call servers answers,** a phone can't find out its own address, which the other phone needs for a direct call or file. Then it asks a public server of **Cloudflare** (STUN) that does nothing else. Cloudflare sees your IP address and when you asked, but not who you are, who the other person is, or that it's Haydn. The app never asks while **Hide my IP address from contacts** or a proxy is on. The address of that server comes with the signed list of servers, so it asks nobody until the first released app.

## Messages over Quilibrium

**Not in the released app yet.** It works in test builds, on nodes of our own. The setting is on from the start, and does nothing as long as the app knows no nodes.

[Quilibrium](https://quilibrium.com) is a network of nodes that many people run. In a chat where both people have this on, messages go over its nodes instead of Haydn's servers.

- **A node sees** your IP address, when you look for messages, and the time of each encrypted message in an inbox with a random address. One phone writes there and the other one reads, so a node can tell **which two IP addresses chat with each other**. The app contacts nodes directly, and not through Haydn's servers, so that it needs those less. With a proxy they see the proxy's address.
- Each chat gets a new inbox every day, and messages are filled up to one of six sizes. So a node learns little from the size, and can't follow an inbox for longer than a day. It can still follow your IP address.
- **By your IP address, a node can also tell which inboxes belong to the same phone.** Each chat has a connection and an identity of its own, so with a proxy, or an address that you share with many people, that is a guess from the times.
- While none of Haydn's servers answers, a locked phone looks there too, about once a minute and after an hour every five minutes, so that it can still tell you about a message.
- Calls in such a chat are set up over the nodes too. A node can't tell a call from messages, but it sees that several come right after each other. While none of our servers answers, only an open app rings. Otherwise you find a missed call.
- **A node doesn't see** your accounts, your usernames, or anything you write.
- Each message goes to two nodes. Once Haydn runs some of its own, one copy is on one of ours, and the other on somebody else's. **We could then put together** the times and IP addresses that our nodes see with what our servers know about accounts. As long as we run all of Haydn's own servers we could do that without Quilibrium too. Once somebody independent runs one of them, a node of ours is the weaker spot.
- Nodes delete messages after 7 days. The sender's phone sends one again every two days until the other phone has it. After you turn this off, your phone still looks there for up to 8 days, for messages that were already on their way. If you asked for a chat before that, it is still set up over the nodes, and then moves to the servers.
- **Haydn's servers still have a part in it.** They hear that something was sent, so they can wake the other phone, and still know who has a chat with whom. They also carry files and calls, and messages that no node takes. Each new chat is registered with them, and they pass on the request, the answer and a few short letters while it is set up. The keys of the chat, which are most of it, go over the nodes if both phones know the same nodes.
- **When your devices change,** your phone also leaves that in an inbox for each contact, on up to four nodes. It is signed and encrypted, and stays for up to 30 days. Your contacts' phones look there every 6 hours, or every 10 minutes while no server answers. So they also hear of a lost phone without our servers. These inboxes change every day, like the others.
- If no server answers, the other person's phone can still say over Quilibrium that they removed a device, encrypted for you. While its nodes answer, such a chat goes on for up to 30 days without our servers. Without news from the servers or the nodes, it stops 24 hours after the last check. So a removal usually takes minutes, but it can take up to a day to have an effect. It could only take longer if somebody blocked all our servers and also ran the nodes that your phone asks.

## Computers of the future

Messages, files and invites by link are protected against quantum computers. Three things aren't yet. Somebody who records them today could open them if such a computer is ever built:

- the name and the short text of a request to chat **by username**
- the outer layer that hides from the passing server what your phone asks another server for. The messages inside have their own protection.
- **calls**, which use the usual encryption of WebRTC

## Profile picture

It is optional. Your phone makes it small and removes hidden details, for example where it was taken. Then it goes to everybody you chat with, and to the other people in your groups, as an encrypted message. The servers can't see it, and can't tell it from a longer text. They keep it as long as other messages. People you haven't accepted, or have blocked, don't get it.

If you change or remove it, the app of the others does the same as soon as it hears about it. Somebody can have taken a screenshot before. It isn't in your backup, so choose it again after a restore.

## Hidden details in photos and other files

Photos often say where, when and with which phone they were taken. Haydn removes that before it sends a photo. It does the same for videos, also for hidden tracks in which cameras and drones write the way they took. Subtitles go with them. A photo or video that it can't clean isn't sent. **PDFs and all other files arrive exactly as they are,** with everything that is hidden in them.

## Spaces

A Space is not a private chat. The server that hosts it can read its channels, its members and their names. In public channels everybody can. **Only private vaults are encrypted** like private chats. Copies of a Space on its backup servers can be read by those servers too.

**Your profile picture** isn't shown in a Space unless you turn on **Show my profile picture here** in its info. Then its servers and members can see it. When you turn it off or leave, the servers delete it within a few minutes, and their backups after about 9 days.

**A Space's name, description and icon** can be seen by its servers and by everybody who has an invite. Your phone makes the icon small and removes hidden details, for example where a photo was taken.

**Channels for some roles only** are closed for the other members. The app doesn't show them such a channel, but its name and topic still reach every member's phone. These channels aren't encrypted: the Space's servers can read them like any other channel. For something that nobody else may read, use a private vault.

**Moderators see what you report:** the message, your name and your reason. The Space's server also keeps a list for them of what moderators did, for example who banned whom, without the text of any message. Entries go after 90 days.

**Photos, files and voice notes in a channel** stay on the Space's servers as long as their post. Your phone encrypts them, but the key is in the post. So whoever can read the channel can open them, and in every channel that isn't a private vault that includes its servers. As in chats, photos lose their hidden details, such as where they were taken, before they are sent.

- **A Space's servers see your IP address** together with your account, because the app contacts them directly. With a proxy they see the proxy's address.
- **Somebody who knows your account number can ask a Space's server whether you have ever used it.** The app needs that answer when you delete your account. Your number is long and random, and your contacts and the other members of your Spaces have it.
- Voice rooms carry only sound. Private chats and groups are different: their calls are encrypted from phone to phone, also with several people.
- **Its servers know whom a message mentions or answers,** because they tell that phone.
- Voice channels in a Space aren't end-to-end encrypted: the Space's server hands out their keys, so whoever runs it could listen.

Posts and edits in public channels carry a signature of their author. So whoever kept a copy can prove who wrote it, also after it was deleted. The Space's servers check these signatures, your phone doesn't. So in every channel that isn't a private vault, you rely on the server for who wrote a message and what it says.

What people edit or delete in a Space, also a photo or a file, leaves the server's disk within a few minutes, and its backups after about 9 days.

The owner can delete a Space, or move it to other servers. A server that a Space has left deletes its messages as soon as the owner's phone has collected the last ones from it. If it can't be reached, or the Space's main server can't store them, that has to wait. It can keep the settings and the list of members for up to 90 days, so that members who were away still find the new server. After that, everything about the Space goes there. When a Space changes hands, the servers keep the public keys that prove it. They also keep the account numbers, without the names, of people who left or were removed, so that a copy from another server can't bring them back.

## Deleting your account

In the app: **You**, then **Delete account**. The app asks every server it knows of, and then erases the phone.

- **What goes:** your account, username, requests, invites, message backup and files on those servers, your chats there, the Spaces you own, and what you wrote in other people's Spaces. There, your posts show "Deleted account" without their text.
- **What stays:** messages and files that people already received, and anything they saved. Your number stays on the servers as a mark. Backups of the servers are gone after about 9 days. If a server was restarted after you opened a new chat, it can't tell which mailbox was yours: the encrypted messages in it stay for up to 7 days, and the empty mailbox for up to 30. If you once handed a Space to somebody else, the keys that prove it may stay.
- **If a server doesn't answer,** the app names it. You can try again later, or erase the phone anyway. Then that server keeps what it has. The app can't ask servers that it has forgotten, for example after a restore from the 24 words, or after you removed a Space from the phone because its server didn't answer.
- Your contacts see that you deleted your account.

## Searching for GIFs

Your search words go through the server you use to a GIF server that we run. It never hears who searched. What it doesn't know yet, it asks KLIPY, a company with a GIF collection, which then sees the words and our server's address, but not yours. The GIF server keeps words and results for some days, so that the next search for them doesn't go to KLIPY. Your own server holds them in memory for a few minutes. If the GIF server doesn't answer, the words go to GifCities instead, a service of the Internet Archive. Whoever runs a server can choose another GIF service.

## Notifications

Haydn doesn't use Google's notification service. The app asks its servers itself whether something is new. That's why Android shows that Haydn is connected.

**The Haydn Space.** When you set up the app, a switch that is on adds you to our own Space for news and help, once it is open. Its server then sees your account and your IP address, and the other members see your name. Turn the switch off if you don't want that, or leave the Space at any time.

For Spaces, the app stays connected to each Space's server while Haydn is closed, unless you choose **Nothing** under **Alerts** in the Space info. So that server sees when your phone is reachable. If you mute a group, the phones of its members hear about it, encrypted, so that they don't wake yours. A muted chat with one person stays between you and your phone.

While your phone is unlocked, an alert shows who wrote and what, so that you can answer from it. Android can show it to other apps that you gave access to your notifications. Turn off **Messages in alerts** if you don't want that. On a locked phone, in a locked chat, or while Haydn itself is locked, an alert never shows who wrote or what. A call shows who is calling. On a locked phone it only does if you turn off **Hide details when locked**.

## On your phone

Messages and keys are stored encrypted, and Android leaves them out of its cloud backups. A voice note that you haven't sent yet is an ordinary file in Haydn's own storage, which other apps can't open. It stays there while Haydn is locked, and goes when you send or delete it or when the app starts again. The 24 recovery words open your account, so whoever has them has everything in it. We can't restore them.

**Disappearing messages** are deleted by each phone itself, by its own clock. A phone that is off, or has closed Haydn, still has them until Haydn runs again.

**Editing a message, or deleting it for everyone,** changes it on every phone in the chat as soon as that phone is online, also in the message backups. Everybody sees that a message was edited or deleted. Somebody may have read it before, or kept a copy, and a phone with an older version of Haydn doesn't delete it. The servers keep the encrypted message or file, which they can't read, for as long as the table above says.

## The website

The page `haydn.chat` tells people about Haydn and leads to the download. The app itself never contacts it. **Cloudflare** hosts the page, so it sees who visits it: your IP address, your browser, the page and the time. We have its visitor statistics turned off, and the page sets no cookies and loads nothing from anybody else.

- The download itself comes from `relay.haydn.chat`, our own server, which then sees your IP address.
- **No app traffic goes through Cloudflare:** no messages, files, calls, Spaces or GIFs, and the app isn't downloaded from there either. Your phone connects to the servers directly.
- Cloudflare also runs the directory (DNS) that says which address `relay.haydn.chat` and our other server names have. When your phone looks one up, your internet provider usually asks for it. So Cloudflare can see that somebody at that provider uses Haydn, sometimes with a part of their IP address, but not who it is or what they send. With a proxy, the proxy looks it up.
- **Invite links never go to the website.** They start with `haydn://` and open the app.

## Who is responsible

**Raphael Boullay Le Fur**, the lead developer of Haydn ([clquwu on GitHub](https://github.com/clquwu)), rents and runs Haydn's own servers and is responsible for what they store. Whoever runs another server is responsible for that one.

## How to reach us

There is no email address. Bugs go to [GitHub issues](https://github.com/clquwu/haydn/issues), questions to the Haydn Space once it is open, and security problems to a [private form on GitHub](https://github.com/clquwu/haydn/security/advisories/new).

- **Issues are public.** Everybody can read them, and copies can stay after they are deleted. Never post recovery words, private messages, invite links or other people's names there. The Space is public too.
- Only the people who run Haydn's repository can read what is sent with the private form. GitHub can read it as well.
- GitHub needs an account, and its [own rules on privacy](https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement) apply there.
- Nobody from Haydn ever asks for your 24 recovery words.

## What we can't do yet

- Delete an account without the app or its 24 recovery words. Nobody else can prove that it is yours. Uninstalling the app only deletes what is on the phone.
- Make a server delete something while it is down, or one that runs an old version. The app tells you when a server hasn't confirmed it.
- Hide who chats with whom from the servers.
- Promise what other people's servers do. Each server says who runs it, in which country, and where to report problems, at `https://SERVER/v1/node`. For the servers on Haydn's list, the app shows the first two under **Other servers**. Ask them about your data there.
