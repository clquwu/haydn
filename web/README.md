# Haydn in a browser

A linked browser shows your chats and sends messages through your phone. It works while Haydn is open on the phone, and with **Stay connected** also in the background, but not while the phone is locked.

```sh
core/scripts/build_web_coppice.sh                 # once: builds the Coppice browser module into web/vendor
python3 -m http.server 8790 --bind 127.0.0.1 --directory web
```

The first version of the app hides the linked browser. For a phone that can link one, build the app with it, in `mobile/`: `./gradlew :androidApp:assembleDebug -Phaydn.linkedBrowser=true`.

Open `http://localhost:8790`. On the phone choose **You → Linked devices & browsers → Link browser or device**, copy the link and paste it in the browser. The browser must be able to reach the relay named in the link. Anywhere except `localhost`, serve the page over HTTPS, or the browser refuses to create keys.

## How it works
1. The browser makes its own device key in the Coppice module (`create_device`). The 24 recovery words never reach it.
2. The phone shows the browser's ID and approves it by signing a new account statement. The browser checks that signature.
3. The phone sends a random channel key, sealed with the one-time key in the link.
4. Both ends then exchange AES-256-GCM messages through `/v1/companion` on the relay, which keeps them in memory for at most five minutes and cannot read them.

Chats stay in the page's memory and are gone when it closes. Only messages the phone has not confirmed yet are saved, sealed with a key that scripts cannot export, until the phone has them or the browser is unlinked. Locked chats, hidden messages and expired messages are never sent to the browser. It only learns the IDs of locked chats, so that it keeps what waits for them.

Removing the browser on the phone ends the channel. An open page is told at once and deletes everything. A page that misses this finds out from the account's signed list of devices, which it checks at every start and while the phone is silent. A dishonest server can hold both back, so nothing here can promise that chats already on the screen disappear. New ones no longer arrive.

## Tests
```sh
node --test web/tests/*.test.mjs
```

## Not built yet
- Working while the phone is off. The browser is an approved device, but it is not a member of each chat yet.
- Opening photos, files and voice notes, reactions, and calls.
- The channel key does not change while a browser stays linked. This needs a security review before release.
