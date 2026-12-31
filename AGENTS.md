# Haydn: rules for agents and contributors

Haydn is a free, open-source (AGPL-3.0), post-quantum private messenger. Anybody can answer an invite in under 2 minutes, without a phone number.

- **Two projects:** `haydn` (public) holds the apps, `haydn-nodes` the servers. Server code never goes into `haydn`. These rules apply to both.
- **Before you start:** read [docs/START-HERE.md](docs/START-HERE.md) for what is done and what comes next.
- **The owner** is the person who runs this project. "Ask" means: wait for the owner's yes. Silence, an agent or a tool is never a yes.
- **Conflicts:** if something contradicts an earlier decision, say so. Don't guess.

## 1. What Haydn promises
1. No phone number, no email address, and users never pay.
2. No files on Quilibrium.
3. Haydn has to keep working as far as possible without our servers. Whenever possible, use one of our servers and one from another operator, so that neither sees the full picture.
4. Never silently show an IP address that somebody chose to hide, go around a proxy, or start a new group in place of a lost one.
5. The 24 recovery words never reach a browser. The linked browser stays hidden until it had its own security rounds.
6. Everybody can use it: TalkBack, large text (200%), touch targets of 48 dp, good contrast (WCAG AA), plain words.

## 2. Honest words
1. The app, the documents and the website only claim what is true today and what a test shows.
2. Assume that every server keeps records, ours too. Never write "zero logs" or "guaranteed", or that a check or signature proves it.
3. No host may collect or share logs about people. Whoever does is taken off the signed list, and we say that we would probably not find out.
4. Until an outside expert has checked the encryption, Haydn is called a beta and says so.
5. New information about people, or a new outside company: ask first. The privacy notice says it before users get it.

## 3. Encryption and security
1. Accounts and message encryption come from our version of the Coppice SDK. Each fix in it also goes out as a public pull request.
2. Six parts of our own are approved: the shared key for groups, sealed requests between servers, vouchers for files, the lock on notes that wait on the phone to tell contacts about a new phone, the lock that lets only the 24 words open the account keys of chats and Spaces, and the second lock on the sound of group calls with more than 8 people, so that the server passing it on can't listen. Any other new encryption: explain in plain words why it is needed and what could go wrong, then ask. Build nothing before the yes.
3. Only one part of the app writes to the SDK's protected storage.
4. Security is checked in rounds over the code, with tests that try to break it, until nothing serious is left: the whole code before the first release, every 3 months and after large changes, and otherwise what changed and what it touches before each release.
5. Fix every real bug that is found.

## 4. Older versions
1. Before the first release, they don't matter. Remove code that only exists for them.
2. From the first release on, each app version works for at least 3 months after a newer one is out.
3. Always keep what future updates need: version numbers, database upgrades, and ignoring what isn't known yet.

## 5. What agents may do
| | Without asking | Ask first |
|---|---|---|
| Code | Commit and push finished work whose tests pass | An app or server release |
| Live servers | Read their status, install a release the owner approved | Any other change, their settings, the server list, deleting data |
| Website | Correct wrong facts, spelling and broken things, then tell the owner | New sections, promises and design |
| Quilibrium and Sia, public | Once the final tests have passed: small tests with throwaway accounts and no spending | Everything before that, and anything larger |
| Words in public | Pull requests to the SDK | Answers, news and posts: draft them, the owner approves |
| Design of the app | Repair what is clearly broken | Everything else |

Once the final tests have passed, the released app uses both networks normally.

**Never:**
- spend, rent or buy anything, or open an account, without a yes
- create, see or store the private keys of the people who sign the server list
- put secrets, private details or server addresses into a repository, a log or a chat
- look into or change other people's projects on the same machines
- copy AGPL or GPL code from Quorum, or read, copy or summarize Klearu's source code

## 6. How agents work
1. Gemini writes the code. Claude plans, writes the tasks and reviews every change. Codex can review as well. Other models only after asking.
2. The main agent decides how many agents run, by how busy the computer is. Builds and phone tests take turns.
3. Each agent works in its own copy. The main agent puts the results together, and nobody edits the same files at the same time.
4. Say plainly what failed, what wasn't tested, and why.
5. The owner's phone: once before each release, with everything on one list. Only the "Haydn Test" copy, never the owner's own Haydn, settings or other apps.

## 7. Android design
- `HaydnTheme` with Material 3 Expressive, the phone's own colors, and a neutral gray where there are none. No fixed green.
- `DM Sans` and `JetBrains Mono`. No em dashes in texts of the app.
- After each change to the look, with JDK 21: `:designSystem:testDebugUnitTest` and `:androidApp:compileDebugKotlin`.
