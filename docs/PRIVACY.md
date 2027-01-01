# What Haydn knows about you

**Updated:** 1 January 2027. Written by the people who build Haydn. No lawyer has reviewed it.

**Haydn is a beta. No outside expert has checked its encryption yet.**

## In short

- Nobody but the people in a private chat can read it: not us, and not the servers. That goes for messages, photos, files, voice notes and calls, as long as you have the right person, see the next point.
- **When you find somebody by username, the servers say whose account it is.** A dishonest server could name its own account and sit between you. If your servers name different people, Haydn sends nothing. If one of them doesn't answer, the other's word is only enough when the signed list says that both belong to the same operator. To be sure, compare the security code in the chat's info with the one on the other phone when you meet. An invite link that reaches you unchanged doesn't have this weakness.
- **The security code belongs to your two accounts, not to your phones.** It stays the same when somebody sets up a new phone, also if a thief with their 24 words did that. So a new phone of somebody you checked counts as not checked, and the chat says so. Ask them in a call or in person.
- **The first time, you trust the website that you get the app from.** Whoever breaks into it could offer another app. To be sure, [check your download](../README.md#check-your-download). After that, Android only accepts updates signed by us.
- There is no phone number, email address, advertising or tracking in Haydn. The app sends us no statistics, and a [crash report](#crash-reports) only if you say yes.
- **Servers aren't told who chats with whom.** For each chat, your phone makes a separate account, and only the other person learns that it is yours. A server sees that two of these accounts chat, when, and how much. Somebody who runs the servers and wants to know could [still work it out](#who-chats-with-whom), and write it down.
- **Read receipts are on** until you turn them off. In a chat with one person, you both see when messages are read. They are encrypted, but a server sees that your phone sent something and may guess what it was.
- **Typing is shown** until you turn off **Typing indicator**. In a chat with one person who wrote or read something in the last few minutes, their phone sees that you're writing. It is encrypted and not kept, but it is one more small message that a server or node sees.
- **A photo to view once** can be opened one time, and is then deleted from both phones. The app stops screenshots of it. It can't stop somebody from photographing the screen with another phone.
- **Note to self** sends nothing to anyone. With message backup on, the text is backed up, encrypted like your messages. Photos, files and voice notes in it stay on this phone only, and are lost with it.
- **Your IP address and your account can still be linked** as long as the same people run all the servers. Today we run all of Haydn's own servers: one in Austria, rented from **netcup**, and one in Germany, rented from **IONOS**. Both companies see which addresses connect to their machines, like any provider. Whoever has the machine itself could also get at what the servers can read.

## What a server stores

This is what our program does. Nobody can check from outside what a server really keeps, see [below](#what-whoever-runs-a-server-may-do).

| What | Can the server read it? | How long |
| :--- | :--- | :--- |
| Your account number and the public keys of your devices | Yes | As long as the account exists, see [Accounts that nobody uses](#accounts-that-nobody-uses) |
| The month in which each account was last used, also the ones made for chats | Yes, only the month | As long as the account exists |
| Your public username, if you choose one. Your display name isn't shown with it | Yes, and so can anybody who types it | Until you remove it, or don't use the account for a year. If you remove it while a server doesn't answer, it stays there until the server is back and your phone could remove it. The app says "Waiting to remove username" until then, and this phone doesn't publish it again by itself, also if your account has other devices. If you publish it again on another device, this phone shows it too. Another device can also bring it back without you wanting it: it renews the signature of your username by itself, some weeks before a year is over or when the phone that signed it is gone, and may not know yet that you removed it here. (The first version of the app has no second device.) Once it is removed everywhere, the server notes the username for about 10 days more, or as long as it has a backup from before, so that a restored backup doesn't bring it back. |
| For each chat, the two accounts that were made for it, when messages pass, and when a call starts and ends. Not whose accounts they are | Yes | As long as the chat exists, and the accounts up to 30 days more |
| Private messages | No | At least 14 days, then deleted once they aren't needed any more. Each chat is on two servers, unless that is turned off. In each chat, the person who accepted the request decides this for both |
| Photos, files and voice notes that didn't go straight from phone to phone | No, only their size and for which chat they are | 7 days, or what the server's operator has set |
| Invites and requests to chat | When they were made. For a request by username, also who is asked. Not who sent it, and not the name or text | An invite that nobody uses for up to 7 days, or until you take it back. Otherwise up to 30 days. One that is accepted late can stay for about 60 days, or longer if the answer is sent again |
| Message backup. It's on unless you turn it off. It runs every 4 to 8 hours, also when nothing is new, or when you tap **Back up messages now**. If you lose your phone, the messages of about the last 9 hours can be missing, and more if the phone was off or Haydn closed since then, for example after a night. The backup settings say when the last one was made | No | Until you turn it off, or a year after your account was last used. When it's full, the oldest messages go first, and the backup settings say so. A server that can't be reached when you turn it off deletes it later |
| Your contact list for restoring your account. It is saved together with the message backup, every 4 to 8 hours, also if you turned that off, or when you tap **Sync contact list now**. New contacts, groups and Spaces are missing after a restore if you lose your phone before that. For each group it also says who made it and has a short mark of the phone they made it with, and for a contact the secret of the letterbox on Quilibrium where they leave news about their phones. For each chat it has its accounts and servers, and its secret, which only your 24 words open. For a group that you made, it has short marks of who is in it. It also has up to the last 64 people you blocked. The list has one to four parts of fixed sizes, so the server only sees roughly how long it is: a few, some dozens or some hundreds of chats. Above about 300 chats, the parts get larger in three steps, each twice as large. With around 2,000 chats it gets full. Then the names of the people in groups and the secrets of letterboxes are left out first. Next come the secrets of the chats that were quiet the longest, and then names. The backup settings say how many chats would need a new invite after a restore, and how many would come back without a name or not at all | No | As long as the account exists |
| The number of a deleted account or Space, or of a chat that was closed, and nothing else about it | Yes | For good, so that an old phone or a backup can't bring it back |

### Accounts that nobody uses

- **An account that nobody came back to after its first day** goes after 30 days, unless it has a username or saved messages.
- **An account that wasn't used for a year** loses its username, backups, files and requests on that server. Only its number and the public keys of its phones stay, so that your contacts still recognize you if you come back with your 24 words. Nobody else can take your username. If only your phone was off, it publishes the username again by itself once it is on. If a server loses it twice, that takes up to a day. With a second device on your account, no device does this, because you may have removed the username on the other one. Then publish it again yourself. After two more years, that goes too.
- **A chat** goes when neither side was there for a year.
- After that, your 24 words don't open anything any more. You make a new account, and your contacts add you again.
- To know this, each server keeps the month in which an account was last used, and no more exact time.

Servers keep encrypted backups of all this for about 8 days, and of message backups a day longer. If no newer backup could be made, the last one stays. Before an update or a restore, a server also keeps a copy of its data on its own disk for up to 7 days.

**Files are also kept on Sia**, a storage network of many independent hosts, usually about 15 minutes after they were sent. They are encrypted before they leave your phone.

- **When one of our servers is down,** the other one can usually still get its files from Sia. That needs the list of what lies where, and this list is on one machine. While that machine is down, you only get files that are on the disk of a server that works. The others wait until it is back. If the list were lost, the app would ask the phones that sent the files.
- **Whoever breaks into one of our servers** could delete the files of all of them on Sia, but not read them. Files that are still on a server's own disk stay.
- **A host on Sia sees** pieces of large blocks, each made of many files together, and the address of our server. It isn't told whose files they are or how many, and can't see what is in them.
- **Your phone never talks to those hosts.** Files always come through our servers, so the hosts don't see your IP address.
- Our servers keep the list of what lies on Sia themselves, with the number, size and time of each file. They share it with each other, so each of them knows what the others stored, but not whose it is. Servers of other people don't get this list.
- When a file is deleted, our servers no longer give it out. Its encrypted pieces disappear from the hosts with the last file of its block. That can take as long as files are kept, usually 7 days.

**Our program writes no log of requests or IP addresses.** A changed one could, and you couldn't tell. While a request is being answered, a server has to know the address it came from. Its firewall also counts new connections per address for a short time, to stop attacks. The server also counts open downloads, waiting questions, new accounts, GIF requests and linking attempts per address, only in memory.

## What whoever runs a server may do

**Nobody who runs a server on Haydn's signed list may collect or share logs about people.** That goes for us too. If we learn that somebody does, we take their server off the list. *Not in the released app yet:* the app then leaves that server by itself, and your chats go on over other ones. A server that you added yourself stays until you remove it.

**This is a rule, and we can't check it from outside.** If somebody broke it, we would probably not find out. So assume that any server could keep records of what it sees, ours too. What it can't do is read your private chats, because it never gets a key.

**A server can also lose or hold back messages.** In a chat with one person, the phones number their messages, encrypted, and tell each other which ones arrived. So they notice when one is missing, and send it again over the other server. If it stays missing, the chat says "A message from … didn't arrive". The other phone hears that a message arrived, but not that you read it, unless read receipts are on. In a group a missing message is only noticed, not sent again. The last message can stay unnoticed when every server holds everything back.

## A server in New York

**As soon as that server is in use:** one server on Haydn's list is in New York, in the United States, and somebody else runs it, not us. It keeps none of your chats. It only passes your requests on to our servers, so that these don't see your IP address. **What it could still find out:** everything goes through it, so whoever runs it can compare the times. When one phone sends something and another one gets something in the same moment, again and again, the two probably chat with each other. It would then know two IP addresses, but no account, no name and no message. With a second operator that only passes requests on, the app could divide them so that neither sees both sides. There is none yet.

**The rule: whoever keeps a chat never passes on requests about it.** Otherwise one server alone could tell by the time which IP address belongs to a chat. Your chats, groups, files, contact list and message backup are on our two servers. The signed list says for each server whether it keeps chats or passes requests on. Nobody outside does both. If more operators join, some of them may keep chats together with one of our servers. We decide that when there is one, and then say so here.

- **It can see** your IP address, when your phone is connected, and how much it sends and gets. It can't open any of it, and isn't told for which account or chat it is. If your phone uses it for a call, it learns more, see "During a call" below.
- **It never gets a key.** So it can't read messages, files or names.
- **It is outside the European Union,** so other laws apply to it than to our servers in Austria and Germany.
- **While it doesn't answer,** our other server does its work, so that your messages still go out. The same people, we, then see your IP address and your chat's accounts. Your phone first checks that it really is down, and goes back to it by itself.
- **While both of our servers are down, or New York and one of ours,** nothing goes directly to the last one instead, because it would then see everything. The app waits and says so, or uses Quilibrium.
- **The price:** we have both copies of your chats. They are encrypted, but whoever gets access to our two servers, by breaking in or with a court order, finds the technical data of all chats there: accounts, times and sizes.
- This only helps as long as they and we don't compare records. We also can't check that several servers with different names aren't run by one person.

If you add a server by hand, you decide. The app then uses it as you want, also for both.

## Who chats with whom

Your real account is the one with your username and your backups. Each Space gets an account of its own too, see [Spaces](#spaces). For a chat, your phone makes another one, and the other person's phone does too. Both show each other, encrypted, whose they are, together with the signed list of their phones. So while a chat is set up, no server is asked about the real accounts. The servers only see the two new ones. Your phone also gets new ones ready ahead of time, so that the moment says little.

**In a new chat, some things wait** until your phone has checked with the servers that the other person's phone still belongs to them. That is usually a few minutes, or some hours if the other person uses other servers than the chat. Until then, calls and files go through a server, so the other person doesn't see your IP address, and your picture and invites to groups aren't sent to them yet. If that phone was removed, the chat stops and says so.

A server that set out to know could still learn something:

- **Your phone watches both real accounts,** yours and the other person's. That way it notices a removed phone. In a new chat it begins with that 2 to 12 minutes later, at a random time. If Haydn was closed at that time, it begins 0 to 3 minutes after Haydn opens again. If the chat is on a server that you don't use yourself, that server gets the signed list of your phones 1 to 6 hours later, so that the other phone can ask there. Each is a question of its own that stays open and goes through our other server. It doesn't say who asks, and usually nothing more is asked when you send something. The question about your own account begins 1 to 5 minutes after your phone comes back online or is unlocked after a while, and no message starts it. **The one about the other person can begin at the same moment as the chat with them:** within about a minute, or at once if a message is waiting. That is so nearly each time you unlock your phone for a message. With only one server, or through a proxy, your phone still looks up both accounts together before it sends or gets messages. One of our two servers is enough to compare the times. After some days that is more than a guess, and it could know who chats with whom. Our program makes no such list. Assume that a server could.
- **Whoever runs both servers** can compare times, and which IP address wrote when. Today we run both. For chats, that ends as soon as somebody else passes your requests on, see [A server in New York](#a-server-in-new-york). Spaces are still asked directly, so a Space on our server shows us your IP address, and the moments can show that it belongs to your chats.
- **What happens at the same moment.** When you unlock your phone, or its network changes, it asks about all your chats at once, each in a question of its own. Whoever compares these times over some days can tell which chats are on the same phone. Your real account isn't among them. What it needs, for example requests by username and backups, your phone asks for at other times that don't depend on your messages, unless you wait for it yourself. If you removed your username, for example, and a server refuses that or doesn't answer, your phone tries it again right after an unlock only during the first 15 minutes. After that it waits for such other times too. Your phone saves your contact list and message backup, both encrypted, every 4 to 8 hours. It picks each time at random hours before, whether or not something is new, so these times say hardly anything about your chats. A save with new messages looks like one without: the same requests with the same sizes. Some things still show. For about every 64 KB of text there is one part more, and it takes some more requests when something in an older part changes or goes. Nothing is saved if you haven't used your phone since the last time, or while it is off or Android has closed Haydn. And your phone saves at once when you change your servers, get a first username, turn the message backup on or off, or tap one of the buttons.
- **If you only ever use your phone for some seconds at a time,** it can't always wait for such other times, because it can only sign something while it is unlocked. What has waited for hours is then done 2 to 12 seconds after you unlock your phone or open Haydn, and only one thing each time: saving your contact list, your message backup, or something about your username. The server sees that your real account was active at that moment, and can compare it with the chats that were. After a few such times it could know which chats are yours. Saving can happen this way about once a day. Looking for requests by username usually adds nothing to this: your phone signs that question ahead, for a random time 3 to 45 minutes later, and sends it then, also while it is locked. But if Android closes Haydn each time you lock the phone, it has to ask in such a moment too, up to about five times a day.
- **With only one server, or with a proxy,** your phone asks about all its chats in one question. That server then knows which of these accounts are on one phone. Otherwise each chat has a question of its own, up to 50 on each server. With more, some share one.
- **A request by username** says who is asked. That can't be hidden, because the username belongs to that account. The answer comes from that account too, just when the new chat begins. So the server can guess which new account belongs to the person who was asked, but not who asked. An invite link gives away neither.

## Groups

A group has one key that everybody in it shares. The phone of the person who made the group makes it and sends it to each member through their private chat, so it is protected like that chat. A message is encrypted once and put into a box on two servers, where everybody in the group fetches it. It is on only one server if the person who made the group turned off keeping chats on two, or while no second server can be used. The phone of each member signs what it writes, so nobody else in the group can write in your name.

- **A server sees** the box, when something is put into it and how large that is, and which connections ask about it. With two servers or more, those come from the server in between. It doesn't see who is in the group, how many there are, who wrote what, or the group's name. With a message, the server also gets the name under which locked phones in the group ask for news. It could already tell that by the time.
- **Files and calls in a group** go under two accounts that your phone has only for that group: one for files, one for calls. They are not those of your private chats, and not your real one. For about three weeks your files in the group come from the same account, so a server can tell that they are from one person, but not who that is. A call goes through a server that sees your IP address, as in a private chat.
- **It could guess** that phones which always fetch from the same box belong to one group. Whoever runs all the servers could compare that with IP addresses.
- **When a group is made or people are added,** a server can guess at that moment that the maker's private chats with these people belong to one person, because all of them get the key within a few minutes. They are waiting for it, so the app doesn't delay it. Later the maker's phone gives each member something new about once a week, each at a random time of its own and never several right after each other. Removing somebody shows nothing like that: it is one message for the whole group.
- **A stolen phone** opens what is still on the servers, which is up to 14 days, and what comes after it, until the maker removes that member or that person sets up a new phone. If nobody notices, that can be up to 16 days, or longer while the maker's phone or that person's phone is off or only on for a short while each day. Only the phone of the group's maker can change the key. While it is off, somebody who left could still read what is written, if they kept the key. In a private chat the key changes much more often.
- **Whoever is new sees nothing from before.** Whoever leaves or is removed keeps what they had.
- **Everybody in the group sees** everybody's name and gets their account number. Your picture only goes to those you also chat with.
- **If the maker of the group sets up a new phone,** the group can only be read until your chat with them is set up there again. Then the group goes on with a new key, and the chat says so. Your phone only takes that key from a phone that is alone on the maker's newest signed list. If the maker closes the group, or never comes back, it can only be read. Nobody else can take it over, because then a server or a member could do that unseen. A private channel of a Space can only be read after its maker sets up a new phone.
- **If somebody in the group sets up a new phone,** they get nothing from the group until their chat with its maker is set up again. Then the maker's phone gives them a new key by itself, and a line in the maker's chat says so. They don't get what was written in between. Somebody who found their 24 words gets in the same way, so the maker can take them out. Nothing counts any more that their old phone writes, once your phone knows about it. If you have a chat with that person, that is usually within about a minute while Haydn is connected, or after it connects again. What the old phone wrote before that can still appear. In a new chat it can take up to 12 minutes. This also works if you archived the chat with that person: as long as you share an open group, your phone keeps asking a server of that chat whether their list of phones has changed. The question doesn't say who asks. With a proxy it can take up to 15 minutes then. If you never had a chat with that person, your phone only learns it when the maker's phone changes the key. If you never had one with the maker, your phone doesn't notice that the maker's phone was replaced.
- Muting a group stays on your phone.
- The signatures aren't protected against quantum computers. The messages are.

**Room for files.** The account of a single chat gets little of it, because a phone makes a new one for each chat, and somebody could fill a server with thousands of them. So your real account gets vouchers, ten at a time and ahead of time, and your phone pays with them in the chat. The server signs them without seeing them. It can tell later that a voucher is real, but not to whom it gave it, as long as it shows everybody the same key. A changed server could give one phone a key of its own and recognize it by that. So your phone gets that key from your second server, which asks for it once and gives everybody the same. Your real account only asks for vouchers signed with that key. If something doesn't fit, the phone takes no vouchers from that server for a while, and files go another way. **This doesn't help if both servers work together,** or with only one server. If the second server can't do this yet, your phone looks at the key twice without saying who it is and compares. That makes the trick harder, but a server that few phones use could guess whose look it is.

## After you set up a new phone

**Your chats go on by themselves,** with the messages from before above them, as far as they are in your backup. The keys of messages were only on the old phone, so the two phones make new ones. Nobody has to tap anything, and the chat says "Ada set up Haydn on a new phone."

- **Whoever has your 24 words can do the same:** go on with your chats, and read what your contacts write from then on. Your contacts see the line about the new phone, and a contact who checked the security code with you sees that the new phone isn't checked. Your old phone says that your account was set up on another phone. So keep the words where nobody finds them.
- **It takes a while.** Each chat gets a random time, usually 1 to 6 hours after the restore, and comes back then if your phone is unlocked, or as soon as you open it. Those whose time has come follow each other 5 to 30 seconds apart. If you only ever use your phone for some seconds, about one comes back each time, so many chats can take days. A server that sees several come back shortly after each other can guess that they belong to one person. It can guess that already from the questions at each unlock, see [above](#who-chats-with-whom). The other person's phone has to be on too. Until then, text that you write waits on your phone, and photos and calls don't work in that chat.
- **If you still use the old phone** and turn off **Remove all other devices** when you restore, your chats stay on the old phone. On the new one you can only read them.
- **If the other phone doesn't answer within a week,** the chat says so, and you can send a new invite. Both phones go on trying for 60 days.
- **Only the newest phone gets in.** Each phone checks that the other one is on the newest signed list of the account it knows. A phone that was replaced isn't.
- **What doesn't come back:** chats that you deleted or archived before the last backup, usually within 8 hours. People you blocked before the last backup stay blocked, up to the last 64. If you deleted or blocked somebody after it, they can be there again, and you can delete or block them again. New chats from after the last backup are missing.
- **Servers** see that the two accounts of a chat, which they knew already, set it up again. The secret of these accounts comes from your contact list, which only your 24 words open.
- **What can be missing:** the last messages that somebody sent before your restore, if neither phone had read them.

## Your IP address

- With two or more servers, the app never contacts one directly for messages and files. (Calls and Spaces are different, see below.) One server sees your IP address but can't open the request. The other one opens it but doesn't see your address. As soon as somebody else than us is on the list for that, it is their server that sees your address, and it keeps none of your chats. The first one does see when an answer comes back, so it can guess when you get something, but not what or from whom. **If the same people run both, or the two compare their records, they could put the two together.** This helps more once somebody independent runs one of them, as long as the two don't work together. If none of your other servers answers, another server from Haydn's signed list, or Haydn's spare server, passes the request on in the same way.
- To do that, the phone needs each server's key. Servers on Haydn's signed list have theirs in it. For any other server that you add, the phone asks that server itself once, unless two of your other servers name the same key. It then sees your IP address, but not your account.
- With only one server, that server sees your IP address.
- Once a day the app asks your servers, and Haydn's spare server through them, for updates and the signed list of servers. If none of your servers answers, you can choose under **App updates** to ask the spare server directly. It then sees your IP address, but not your account.
- With a proxy such as Tor, the servers see the proxy's address. Everything the app sends goes through it, calls and voice channels too: these then only run over a call server, so contacts don't see your IP address either. If the proxy doesn't answer, nothing goes around it. Links are the exception: they open in your browser, which doesn't use Haydn's proxy. Haydn asks you first. You can set it on the first screen, before you create or restore an account. If you open an invite link on a new phone before that, Haydn loads its preview, and one of the servers that Haydn uses sees your IP address. With two servers, that is the one that passes the request on. A server that Haydn doesn't know isn't contacted before you say yes. So open Haydn first, set the proxy, and then tap the link.
- **A linked browser contacts one server directly.** (The first version of the app can't link one yet.) That server sees the computer's IP address together with your account number, even if your phone uses two servers or a proxy. To hide it, use a VPN or Tor on the computer too.
- **The page that shows your chats in a browser comes from a website.** Whoever runs that website, or breaks into it, could change the page and read your chats there. The app on your phone doesn't have this weakness.
- If you remove a browser that is offline, the chats on its screen stay readable there until it's online again or the tab is closed. The same is true if its server holds the news back.
- **People in your calls and voice channels can see your IP address**, because calls connect directly when they can. In a voice channel of a public Space these can be strangers. To prevent that, turn on **Hide my IP address from contacts**. It is off at first. Calls then go through a call server, which can't listen to private calls. Messages never show your address to contacts. While this or a proxy is on, Haydn also asks before it opens a link, because the website sees your IP address.
- **Files and voice notes can show your IP address to a contact too.** In a chat between two people they go straight from phone to phone while both phones are unlocked and connected. The servers then never have the file, and only hear that messages passed. Your phone answers by itself, without asking you, so a contact can learn your IP address while Haydn is running. Only people you accepted can do that, never somebody in a group or a Space alone. On Wi-Fi, files up to 50 MB can come without a tap, but not more than 100 MB a day in each chat. On mobile data only files up to 2 MB can, and not more than 10 MB a day in each chat. Your phone answers no to the others, and they wait on the servers until you open them. So a contact can notice that you are online on mobile data. **Hide my IP address from contacts** or a proxy turns it off, and files then go over the servers. If the other phone doesn't answer, they do too. If you turn on one of the two while a file is on its way, the direct connection ends at once and the file goes on over the servers. What your contact saw before, they still know. In a chat over Quilibrium this also works while none of our servers answers.
- A file that went straight from phone to phone is only on those two phones. Nobody can load it again from a server, for example after you restore your account on a new phone.
- **For a direct file or voice note, one server learns your IP address and the time.** Your phone has to find out its own address first, so it asks one of the servers on Haydn's list or one of yours, without any account. If it can, it takes one of an operator that doesn't keep this chat. If all of them do, as today, that server could still guess by the time which chat it was for. The answer is used for ten minutes, but the phone contacts that server for each file.
- **During a call, up to two servers see your IP address and that you call somebody.** This is the exception to the rule above, because a call would be slower over a third server. The app contacts the servers for calls directly, also when the call then goes straight from phone to phone. It asks one of ours and, if there is one, one of another operator, and uses the closest. Your phone has an account for the calls of each chat, which is used for nothing else and replaced after 20 days. So the server isn't told which chat it is.
  - **What each of them learns:** your IP address, that account, and when it asks. If the call goes through it, also the other person's address, how long the call takes and how much data it has. From when data comes it can tell who speaks, or is muted. It can't listen.
  - **Voice channels of a Space** choose the same servers, with an account for the voice of that Space only. A call server can't listen by itself, but the Space's server hands out the keys. If the same people run both, as with the Haydn Space, they could listen.
  - **What it could still put together:** calls of the same chat within 20 days belong together, because the account is the same. And a call is announced by messages in the chat at the same moment. We keep the chat, so by the time we could still guess which one it is. The other operator doesn't have the chat.
- If you turn on **Hide my IP address from contacts**, a voice channel that shows your address ends. If you set, change or remove a proxy, calls and voice channels end, because they would go on the old way. The next ones follow the new setting.
- **While none of Haydn's call servers answers,** a phone can't find out its own address, which the other phone needs for a direct call or file. Then it asks a public server of **Cloudflare** (STUN) that does nothing else. Cloudflare sees your IP address and when you asked, but not who you are, who the other person is, or that it's Haydn. The app never asks while **Hide my IP address from contacts** or a proxy is on. The address of that server comes with the signed list of servers, so it asks nobody until the first released app.

## Large files

Files travel in encrypted parts, so after a broken connection only what is missing is sent again.

- **The server that has a file can tell** its size in steps (such as 1, 4 or 8 MB), and when each part came and was loaded. On mobile data it gives your phone only the first part of a photo until you open it, so it can notice that.
- **After five days** your phone loads photos and voice notes that you haven't opened, on Wi-Fi, because servers usually delete files after 7. The sender doesn't hear of it.
- **If the servers lost a file,** your phone asks the sender's phone for it inside the chat. So that phone, and in a group everybody's, learns that you don't have it yet.
- **Up to 50 MB:** over the servers if it can't go straight from phone to phone. From 512 KB on, only one server keeps it.
- **Up to 2 GB:** only from phone to phone, while both are unlocked and online.
- **If you or your contact hides the IP address,** a file that the servers don't keep passes through one of them, and is deleted there after five minutes at most. That server sees size and time of each piece, but not your IP address or who sends to whom. If hardly anybody else sends at that moment, the times can still give it away. You have 200 MB a day, counted with vouchers that it can't trace back to you.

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
- **Haydn's servers still have a part in it.** They hear that something was sent, so they can wake the other phone, and still know that the two accounts of the chat have one. They also carry files and calls, and messages that no node takes. Each new chat is registered with them, and they pass on the request, the answer and a few short letters while it is set up. The keys of the chat, which are most of it, go over the nodes if both phones know the same nodes.
- **When your devices change,** your phone also leaves that in an inbox for each contact, on up to four nodes. It is signed and encrypted, and stays for up to 30 days. Your contacts' phones look there every 6 hours, or every 10 minutes while no server answers. So they also hear of a lost phone without our servers. These inboxes change every day, like the others.
- If no server answers, the other person's phone can still say over Quilibrium that they removed a device, encrypted for you. While its nodes answer, such a chat goes on for up to 30 days without our servers. Without news from the servers or the nodes, it stops 24 hours after the last check. So a removal usually takes minutes, but it can take up to a day to have an effect. It could only take longer if somebody blocked all our servers and also ran the nodes that your phone asks.
- **Groups** only use it while none of their servers answers, and by the same rules. Everybody in the group then writes to the same place on two nodes, which changes every day. A node can't see what is written or which group it is. It sees the IP address of each phone that reads or writes there, so it can guess how many people are in it. Somebody who is removed meanwhile can't read what is written with the new key. Files and calls in groups wait for a server.
- The app's own database for Quilibrium isn't encrypted. Whoever has full access to your phone can read in it how many chats use it, which nodes, and times and sizes. Messages and keys aren't in it.

## Computers of the future

Messages, files and invites by link are protected against quantum computers. Five things aren't yet. Somebody who records them today could open them if such a computer is ever built:

- a request to chat **by username** and its answer: your name, the short text, both real accounts with the signed lists of their phones, and which chat it became. The messages in that chat stay protected.
- the signatures in a **group**, which show who wrote something
- the outer layer that hides from the passing server what your phone asks another server for. The messages inside have their own protection.
- **calls**, which use the usual encryption of WebRTC
- the lock on the secrets of your chat and Space accounts, which lies inside your encrypted contact list

## Profile picture

It is optional. Your phone makes it small and removes hidden details, for example where it was taken. Then it goes to everybody you chat with, as an encrypted message. Others in a group don't get it. The servers can't see it, but may guess from size and time that it is one. They keep it as long as other messages. People you haven't accepted, or have blocked, don't get it.

A new picture, and a new name too, reaches each chat at a random time within about 6 hours, or right after you write there. If it went to all of them at once, a server could tell which chats belong to one person. If your phone was off meanwhile, it can take longer.

If you change or remove your picture, the app of the others does the same as soon as it hears about it. Somebody can have taken a screenshot before. It isn't in your backup, so choose it again after a restore.

## Hidden details in photos and other files

Photos often say where, when and with which phone they were taken. Haydn removes that before it sends a photo. It does the same for videos, also for hidden tracks in which cameras and drones write the way they took. Subtitles go with them. A photo or video that it can't clean isn't sent. **PDFs and all other files arrive exactly as they are,** with everything that is hidden in them. If you send a trimmed video in original quality, the parts you cut off can still be in the file, and the other person may see them. A video that Haydn makes smaller only has what you kept.

## Spaces

A Space is not a private chat. The server that hosts it can read its channels, its members and their names. In public channels everybody can. **Only private vaults are encrypted** like private chats. Copies of a Space on its backup servers can be read by those servers too. So only choose servers that you trust.

**Whoever runs the first server of a Space decides what it is.** Your phone believes what it says. Servers check with each other who owns a Space, from signatures, but phones don't do that yet. If it is dishonest, or somebody breaks into it, it can:

- read everything outside private vaults, also channels for some roles only, and listen in voice channels;
- change the name, picture, channels, invites and the list of servers;
- give people roles or take them away, ban or remove them, let others in, and show somebody else as the owner;
- write posts in somebody's name, or change, hide and delete them.

It can't read your chats, and it can't open a private vault. **But it can show somebody as an admin who then invites you to a false vault.** Your phone asks you first. So look at who is in the group, and ask in your chat with an admin you know if you aren't sure.

**Extra servers of a Space** get a copy, so whoever runs one can read the same. If it is dishonest, it can also change the name, picture, channels and invites, take away roles, and ban or remove people. The phones of the owner and the admins can carry that to the first server. What it can’t do there is give somebody more rights or take a channel away. From an extra server, your phone doesn’t take changes to who owns the Space, who its admins are, or which servers it is on, unless the first server hasn’t been used for 7 days. After 7 days without the first server, a backup’s owner, admins and server list count too, so that members can still learn of a move if the first server is gone for good. The owner can put things right on the first server afterwards. So only add servers of people whom you trust with the whole Space. The app says so when you add one.

**If a Space has several servers, one alone can't end it for you.** If the first one says that the Space was deleted, or that you aren't in it any more, your phone asks the others that it uses. Only if all of them say the same, or don't know the Space, does it go from your phone. If one doesn't answer or says something else, the Space stays, and its info says why. After a restore, your phone asks all servers of the Space that are in your contact list. It only counts as deleted if all of them say so. If they don't know it, or say that you aren't in it, it stays in your list, and Haydn asks again about once a day until you remove it. With only one server, its word counts.



**In each Space you have another account.** Your phone makes it when you create or join the Space, and uses it nowhere else. So a Space's server and its members can't tell from it which account you have in chats or in other Spaces. Some things can still show that it is you:

- **Your name.** Your usual one is filled in, and you can type another one when you create or join a Space.
- **Your picture**, if you show it there, **your voice** in voice channels, what you write, and when you are there.
- **A server that hosts several of your Spaces** can notice that they are used by the same phone: they have the same IP address, and the app asks that server for news of them together. The app asks more often about the Space that you have open. So its server can tell which one that is, and when. Whoever also runs the servers of your real account and your chats, as we do for the Haydn Space, could compare those moments too.
  - **What Haydn does against that.** After a start or a change of network, your phone goes back to your chats at once. It only asks the servers of your Spaces usually 1 to 15 minutes later, each at a random time of its own, unless you open your Spaces or are in a voice channel. That is why alerts from Spaces can come later then. The Haydn Space that you joined while setting up the app isn't asked by itself at all, as long as you don't open it or turn on its alerts.
  - **What stays.** If you open Spaces and chats one after the other, or write in both, the moments still show the connection. So does your IP address while both use the same one. If a Space you run has several servers, your phone also keeps those in step from time to time. We want to pass these requests on through another server later, as for chats.
  - **Single steps are kept apart too** where nobody is waiting for them: after a restore each Space opens again at a time of its own, 1 to 6 hours later, or when you open it yourself, and a new profile picture reaches each Space hours later too. Removing your picture is different: all Spaces hear of it at the same moment, which can show that they belong together. With **Open all now** they all open at the same moment, which can show that they belong together. When you delete your account, everything is deleted within minutes, so the time can show what belonged together. Our program doesn't keep that, but whoever runs a server can change the program.
- **A code for a server.** Whoever runs a server can allow only themselves, or people they give a code, to create Spaces there. They know whom they gave a code, so they can tell whose Space it is. The server only keeps that a code was used, not for which Space. As soon as you have typed the address of a server that isn't ours, the app asks it who may create Spaces there, so it sees your IP address before you tap **Create Space**. Joining a Space never needs a code.
- **Private vaults.** Whoever is invited to one learns which member of the Space made its group, and could prove that to others. No server hears of it.
  - **Bans don't reach into vaults.** Somebody who is banned or removed from a Space stays in its private vaults, and can read and write there until whoever made the vault removes them. Your accounts there are different on purpose, so no phone can tell who is who. If you made a vault, a line in it tells you the name that they had in the Space, once your phone hears of it while you use the app. For that you have to be a moderator there. That name comes from the Space's server, which could also invent a ban or keep one from you. So remove somebody only if you know that it is them.
  - **If you leave a Space yourself,** your phone also leaves its vaults, except those you made. Both happen within moments, so a server that has the Space and the vault's messages could guess that they belong together.

The secrets of these accounts are in your encrypted contact list, so that a new phone gets back into your Spaces. They are locked a second time, and only your 24 words open them. A new Space is only saved with the next of these backups, usually within 8 hours, so that a server doesn't see both accounts at one moment. If you own the Space, its info says so until then, and you can save it at once.

**Your phone can lock these secrets, but not open them.** The key that opens them comes from your 24 words and is never saved. The secrets of the accounts that are only for one chat are in the list too, locked the same way. So somebody who copies the data of your unlocked phone can't take these accounts with them. That has limits:
- **It only helps once you saved your 24 words** and the phone forgot them. Until then, the words are on the phone too. After a restore, the key stays in memory for up to an hour if a server didn't answer.
- **After you set up a new phone, the secrets of your Spaces and chats are open on it** until a server of each confirmed the new phone. That happens at a random time for each, usually 1 to 6 hours later, or as soon as you open it. If the server doesn't answer, or you only use your phone for some seconds at a time, it takes longer.
- **If you enter your 24 words again,** for example to save a backup file, the phone checks that nobody exchanged the key that locks. If somebody did, Haydn repairs it and tells you.
- **It doesn't hide what the phone itself uses.** Whoever controls your unlocked phone can use its accounts as long as they control it.

**Your profile picture** isn't shown in a Space unless you turn on **Show my profile picture here** in its info. Then its servers and members can see it. When you turn it off or leave, the servers delete it within a few minutes, and their backups after about 9 days.

**A Space's name, description and icon** can be seen by its servers and by everybody who has an invite. Your phone makes the icon small and removes hidden details, for example where a photo was taken.

**Channels for some roles only** are closed for the other members. The app doesn't show them such a channel, but its name and topic still reach every member's phone. These channels aren't encrypted: the Space's servers can read them like any other channel. For something that nobody else may read, use a private vault.

**Moderators see what you report:** the message, your name and your reason. The Space's server also keeps a list for them of what moderators did, for example who banned whom, without the text of any message. If somebody is removed, the name they had there stays in it. If very many files come in on one day, it also says in which channel, and who posted the most there. Entries go after 90 days, or earlier once there are 500 newer ones.

**Photos, files and voice notes in a channel** stay on the Space's servers as long as their post, or shorter: each channel says how long, and when the Space is full, new files make older ones go. Text and pinned posts stay. When an admin chooses a shorter time, nothing is deleted for that within 24 hours. Your phone encrypts them, but the key is in the post. So whoever can read the channel can open them, and in every channel that isn't a private vault that includes its servers. As in chats, photos lose their hidden details, such as where they were taken, before they are sent.

- **A Space's servers see your IP address** together with your account for that Space, because the app contacts them directly. With a proxy they see the proxy's address.
- **Somebody who knows the number of your account in a Space can ask a server whether it was ever used there.** The app needs that answer when you delete your account. The number is long and random, and only the servers and members of that Space have it.
- Voice rooms carry only sound. Private chats and groups are different: their calls are encrypted from phone to phone, also with several people.
- **Its servers know whom a message mentions or answers,** because they tell that phone.
- Voice channels in a Space aren't end-to-end encrypted: the Space's server hands out their keys, so whoever runs it could listen.

Posts and edits in public channels carry a signature of their author. So whoever kept a copy can prove who wrote it, also after it was deleted. The Space's servers check these signatures, your phone doesn't. So in every channel that isn't a private vault, you rely on the server for who wrote a message and what it says. The owner of a Space can also bring posts without a valid signature to a server, because a Space with older posts couldn't move otherwise, so a dishonest owner could add or change posts in somebody's name.

Our program deletes what people edit or delete in a Space, also a photo or a file, from the server's disk within a few minutes, and from its backups after about 9 days.

The owner can delete a Space, or move it to other servers. A server that a Space has left deletes its messages as soon as the owner's phone has collected the last ones from it. If it can't be reached, or the Space's main server can't store them, that has to wait. It can keep the settings and the list of members for up to 90 days, so that members who were away still find the new server. After that, everything about the Space goes there. When a Space changes hands, the servers keep the public keys that prove it. They also keep the account numbers, without the names, of people who left or were removed, so that a copy from another server can't bring them back.

## Deleting your account

In the app: **You**, then **Delete account**. The app asks every server it knows of, and then erases the phone.

- **What our program deletes:** your account, the ones that your phone made for its chats and Spaces, your username, requests, invites, message backup and files on those servers, your chats there, the Spaces you own, and what you wrote in other people's Spaces. There, your posts show "Deleted account" without their text.
- **What stays:** messages and files that people already received, and anything they saved. The numbers of your account and of those for your Spaces stay on their servers as marks. Each server only gets the numbers it knew already, but one with several of them can guess from the moment that they belong together. Backups of the servers are gone after about 9 days. If a server was restarted after you opened a new chat, it can't tell which mailbox was yours: the encrypted messages in it stay for up to 7 days, and the empty mailbox for up to 30. If you once handed a Space to somebody else, the keys that prove it may stay. After you restored your account on a new phone, nobody can prove any more which chats of the old one were yours. These chats stay on the servers, and the encrypted messages in them go after the time in the table above.
- **If a server doesn't answer,** the app names it. You can try again later, or erase the phone anyway. Then that server keeps what it has. The app can't ask servers that it has forgotten, for example after a restore from the 24 words, or after you removed a Space from the phone because its server didn't answer.
- Your contacts see that you deleted your account. A chat only closes as deleted once every one of its servers says that the account was deleted. If all of them say later that the account is still there, the phone opens the chat again (it checks about once a day).

## Searching for GIFs

Your search words go through the server you use to a GIF server that we run. It isn't told who searched. What it doesn't know yet, it asks KLIPY, a company with a GIF collection, which then sees the words and our server's address, but not yours. The GIF server keeps words and results for some days, so that the next search for them doesn't go to KLIPY. Your own server holds them in memory for a few minutes. If the GIF server doesn't answer, the words go to GifCities instead, a service of the Internet Archive. Whoever runs a server can choose another GIF service.

## Notifications

Haydn doesn't use Google's notification service. The app asks its servers itself whether something is new. That's why Android shows that Haydn is connected.

**The Haydn Space.** When you set up the app, a switch that is on adds you to our own Space for news and help, once it is open. Its server then sees your IP address and an account that is only for this Space, and the other members see your name. Its alerts are off until you turn them on in the Space's info, so your phone doesn't stay connected to it. The app joins 1 to 6 hours after the setup, at a random time, because we also run the servers where you sign up, and could otherwise tell from the time which new account belongs to that IP address. If you tap **Join now** before that, the time can still show it, and its alerts are on as in any Space that you join yourself. Turn the switch off if you don't want that, or leave the Space at any time.

For Spaces, the app stays connected to each Space's server while Haydn is closed, unless you choose **Nothing** under **Alerts** in the Space info. So that server sees when your phone is reachable. If you mute a chat or a group, that stays between you and your phone.

While your phone is unlocked, an alert shows who wrote and what, so that you can answer from it. Android can show it to other apps that you gave access to your notifications. Turn off **Messages in alerts** if you don't want that. On a locked phone, in a locked chat, or while Haydn itself is locked, an alert never shows who wrote or what. A call shows who is calling. On a locked phone it only does if you turn off **Hide details when locked**. While Haydn's own lock is on, a call never shows who is calling, also on an unlocked phone. If you turned on Android's notification history, Android keeps what alerts showed there for a while.

## On your phone

Messages and keys are stored encrypted, and Android leaves them out of its cloud backups. While you record a voice note, it is an ordinary file in Haydn's own storage, which other apps can't open. When you stop, that file is deleted, and the voice note is only in memory until you send or delete it or the app ends. It stays there while Haydn is locked. If the app ends while you record, the file goes when it starts again. While Haydn prepares a video for sending or playing, that is also an ordinary file there. It is deleted right after it was opened. The 24 recovery words open your account, so whoever has them can read everything in its backup and act as you. We can't restore them. On a new phone they bring back your contacts and the messages in your backup, and your chats and groups go on by themselves, see [After you set up a new phone](#after-you-set-up-a-new-phone).

**What you copy** lies in Android's clipboard. Your keyboard, and the app you open next, can read it there. Haydn asks Android not to show copied messages, invite links and crash reports in its preview.

**When you delete a chat,** it goes from your phone at once, and from your backup usually within 8 hours, so if you restore before that, it can come back. What you sent in the last 14 days, or a file from the last 7, can still arrive. Your phone only knows that it did if the other person read it and shows that, so otherwise the servers keep your side of the chat until that time is over, with everything encrypted as before. That includes what the other person writes meanwhile, which your phone doesn't fetch any more. If there is nothing like that, your side goes within 6 hours, at random times that differ for each server. Your side of a group that you made stays 15 days, so that the others can read that it was closed. The other person keeps their copy and isn't told, but in a group the others see that you left or closed it.

**Disappearing messages** are deleted by each phone itself, by its own clock. A phone that is off, or has closed Haydn, still has them until Haydn runs again.

**Editing a message, or deleting it for everyone,** changes it on every phone in the chat as soon as that phone is online. The message backups change with the next one that each phone makes, usually within 8 hours, so that the servers can't tell from the time who is in the chat. Everybody sees that a message was edited or deleted. Somebody may have read it before, or kept a copy. The servers keep the encrypted message or file, which they can't read, for as long as the table above says.

**Your keyboard app sees what you type,** in Haydn as in every app. Haydn asks it not to learn from that. Most keyboards follow this, but Haydn can't check it. So use a keyboard that you trust.

## Crash reports

After Haydn failed, it asks whether it may send a report. **Nothing is sent before you say yes.** **See what’s in it** shows the whole report first.

- **What it says:** the version, the one before if you just updated, your Android version and who made the phone, the hour, the kind of error, where in the app it happened, how long the app was open, which screen was open, if Haydn was in front, whether the phone was on Wi-Fi, mobile data or offline, in which thread it happened, how often this happened on your phone, and your last 20 steps from a fixed list, like "opened a chat" or "came online". For common models from Google and Samsung also the model, the processor, and roughly how much memory and free storage it has. Not for others, because a rare phone could point to you. Each report also has a random number that is used only once.
- **What it never says:** messages, names, usernames, account numbers, addresses, links, file names, keys or recovery words, and not the text of the error either, because that could hold any of them. Nothing in it says who sent it. How often it happened shows that your phone had this before, but not which other reports came from it.
- **Where it goes:** only to a server of ours in Austria. It is encrypted for that server and passed on by our other server. So the one that can read it doesn't see your IP address, and the one that sees your address can't read it. We run both, so we could put the two together.
- **How long:** a report waits on your phone for 7 days at most and is in no backup. The server deletes it after 90 days.
- **Always send** sends later ones without asking. You can change that, or turn the question off, at the bottom of the settings.
- When the app stops, Android itself may keep its own note about it. Haydn reads only the notes about itself.

## The website

The page `haydn.chat` tells people about Haydn and leads to the download. The app itself never contacts it. **Cloudflare** hosts the page, so it sees who visits it: your IP address, your browser, the page and the time. We have its visitor statistics turned off, and the page sets no cookies and loads nothing from anybody else.

- The download itself comes from `relay.haydn.chat`, our own server, which then sees your IP address.
- **Cloudflare doesn't pass on anything from the app:** no messages, files, calls, Spaces or GIFs, and the app isn't downloaded from there either. The one exception is the short question about your own address described under calls, when our servers don't answer it. Your phone connects to the servers directly.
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
- Hide who chats with whom from somebody who runs the servers, watches closely and wants to know. We make it harder, see [above](#who-chats-with-whom).
- Promise what other people's servers do. Each server says who runs it, in which country, and where to report problems, at `https://SERVER/v1/node`. For the servers on Haydn's list, the app shows the first two under **Other servers**. Ask them about your data there.
