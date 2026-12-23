// Messages typed here until the phone has them, and the clean-up of expired ones. Nothing here touches the page.

const RETRY_MS = 8_000;
const utf8 = new TextEncoder();
const bytes = (text) => utf8.encode(text).length;

/** What fits into one message on the phone. A group's messages travel inside other messages, so there is less room. */
export const tooLong = (text, group) =>
  bytes(text) > 28 * 1024 || bytes(JSON.stringify(text)) > (group ? 7_700 : 32_000);

/** Why something didn't work, shown in the chat that it was about. That one may not be open any more by then. */
export class Problems {
  #waiting = new Map();
  #open = null;
  #write;

  constructor(write) { this.#write = write; }

  /** Another chat is on the screen now, or none. */
  open(chat) {
    this.#open = chat;
    this.#write(this.#waiting.get(chat) ?? '');
    this.#waiting.delete(chat);
  }

  say(chat, problem) {
    if (chat === this.#open) this.#write(problem);
    else this.#waiting.set(chat, problem);
  }
}

export class Outbox {
  /**
   * id -> {chat, text, at, tried, state}, where state is `waiting`, `failed` or `sent`. `sending` is true during a request,
   * `tried` is when the last one ended by `performance.now()`, which nobody can set back, and `taken` whether the server took it then.
   */
  #messages = new Map();
  /** Chats that are locked on the phone. What waits for them goes out once they are unlocked. */
  #locked = new Set();
  /** Another number whenever something here looks different. */
  version = 0;

  add(id, chat, text, at) {
    this.#messages.set(id, { chat, text, at, tried: -Infinity, state: 'waiting' });
    this.version++;
  }

  get(id) { return this.#messages.get(id); }
  delete(id) { if (this.#messages.delete(id)) this.version++; }

  /** Puts back what an earlier page left behind. */
  restore(saved) {
    for (const { id, chat, text, at, state } of saved) if (!this.#messages.has(id)) this.#messages.set(id, { chat, text, at, tried: -Infinity, state });
    this.version++;
  }

  /** What has to survive a reload: everything the phone has not taken yet. */
  toSave() {
    return [...this.#messages].filter(([, m]) => m.state !== 'sent').map(([id, { chat, text, at, state }]) => ({ id, chat, text, at, state }));
  }

  of(chat) {
    // Even when the phone has taken it, only the phone's own copy knows whether it was sent.
    return [...this.#messages].filter(([, m]) => m.chat === chat)
      .map(([id, m]) => ({ id, ...m, status: m.state === 'failed' ? 'Not sent' : 'Sending' }));
  }

  /** The IDs to send now, at most one for each chat: a message waits until the server has those written before it. */
  due(now) {
    const ids = [];
    const held = new Set();
    for (const [id, m] of this.#messages) {
      if (m.state !== 'waiting' || held.has(m.chat) || this.#locked.has(m.chat)) continue;
      const pausing = now - m.tried <= RETRY_MS;
      // The phone still has time to answer.
      if (m.taken && pausing) continue;
      held.add(m.chat);
      if (!m.sending && !pausing) ids.push(id);
    }
    return ids;
  }

  /** The phone's answer. After a yes the message is only shown until the phone sends the chat, which it always does then. */
  answered(id, ok) {
    const message = this.#messages.get(id);
    if (message) message.state = ok ? 'sent' : 'failed';
    this.version++;
  }

  retry(id) {
    const message = this.#messages.get(id);
    if (message) Object.assign(message, { state: 'waiting', tried: -Infinity });
    this.version++;
  }

  /** The phone sent `chats`. `order` and `locked` together name every chat there still is. */
  update(chats, order, locked = []) {
    this.#locked = new Set(locked);
    const shown = new Set(chats.flatMap((chat) => chat.messages.map((message) => message.id)));
    const fresh = new Set(chats.map((chat) => chat.id));
    const existing = new Set([...order, ...locked]);
    for (const [id, m] of this.#messages) {
      if (shown.has(id) || !existing.has(m.chat) || (m.state === 'sent' && fresh.has(m.chat))) this.delete(id);
    }
  }
}

/** Sends what waits with `post`, so that the phone gets a chat's messages in the order they were written. */
export class Sender {
  #outbox;
  #post;
  #refused;

  constructor(outbox, post, refused) {
    this.#outbox = outbox;
    this.#post = post;
    this.#refused = refused;
  }

  /** Call it whenever something may have to go out. */
  run() { for (const id of this.#outbox.due(performance.now())) this.#send(id); }

  async #send(id) {
    const message = this.#outbox.get(id);
    message.sending = true;
    try {
      // The phone ignores a repeated ID, so trying again can't send a message twice.
      await this.#post({ id, chat: message.chat, text: message.text });
      message.taken = true;
    } catch (error) {
      message.taken = false;
      if (error.refused) {
        this.#outbox.answered(id, false);
        this.#refused();
      }
    }
    Object.assign(message, { sending: false, tried: performance.now() });
    this.run();
  }
}

/** Keeps what a reload would lose in a `store` with `load` and `save`, one save after the other. */
export class Keeper {
  #outbox;
  #store;
  /** What is in the store. Until that is known nothing is saved, because that would replace it. */
  #saved;
  /** The outbox as of the last save, so that its messages aren't compared every few seconds. */
  #version;
  #last = Promise.resolve();
  #restored;

  /** `restored` is called once what an earlier page left behind is back in the outbox. */
  constructor(outbox, store, restored = () => {}) {
    this.#outbox = outbox;
    this.#store = store;
    this.#restored = restored;
  }

  #next(work) {
    const done = this.#last.then(async () => {
      if (this.#saved === undefined) {
        const waiting = await this.#store.load();
        this.#outbox.restore(waiting);
        this.#saved = JSON.stringify(waiting);
        this.#restored();
      }
      await work();
    });
    this.#last = done.catch(() => {});
    return done;
  }

  async #save(messages) {
    const now = JSON.stringify(messages);
    if (now === this.#saved) return;
    await this.#store.save(messages);
    this.#saved = now;
  }

  /** Saves a new message and only then puts it in the outbox. Fails if it can't be saved, and nothing is sent. */
  add(id, chat, text, at) {
    return this.#next(async () => {
      await this.#save([...this.#outbox.toSave(), { id, chat, text, at, state: 'waiting' }]);
      this.#outbox.add(id, chat, text, at);
    });
  }

  /** Saves what has changed, and puts back what an earlier page left behind. What fails is done by the next call. */
  keep() {
    return this.#next(async () => {
      const { version } = this.#outbox;
      if (version === this.#version) return;
      await this.#save(this.#outbox.toSave());
      this.#version = version;
    }).catch(() => {});
  }

  /** Lets a failed message go out again, but only once that is saved. Otherwise a reload could offer to send it a second time. */
  retry(id) {
    return this.#next(async () => {
      if (this.#outbox.get(id)?.state !== 'failed') return;
      await this.#save(this.#outbox.toSave().map((message) => (message.id === id ? { ...message, state: 'waiting' } : message)));
      this.#outbox.retry(id);
    });
  }

  /** Deletes a message here only once it's gone from the store too, or a reload would bring it back. */
  remove(id) {
    return this.#next(async () => {
      if (this.#outbox.get(id)?.state !== 'failed') return;
      await this.#save(this.#outbox.toSave().filter((message) => message.id !== id));
      this.#outbox.delete(id);
    });
  }
}

/** Tells whether any of `parts` is another one than at the last call. */
export function watch() {
  let last = [];
  return (...parts) => {
    const changed = parts.length !== last.length || parts.some((part, i) => part !== last[i]);
    last = parts;
    return changed;
  };
}

/** Removes expired messages from `chats`, whose lists are new then, and returns when the next one expires. `now` is the phone's time. */
export function dropExpired(chats, now) {
  let next = Infinity;
  for (const chat of chats) {
    let expired = false;
    for (const message of chat.messages) {
      const { expires, quote_expires: quoteExpires } = message;
      if (quoteExpires && quoteExpires <= now) {
        delete message.quote;
        delete message.quote_expires;
        expired = true;
      } else if (quoteExpires) next = Math.min(next, quoteExpires);
      if (!expires) continue;
      if (expires <= now) expired = true;
      else next = Math.min(next, expires);
    }
    if (expired) chat.messages = chat.messages.filter((message) => !message.expires || message.expires > now);
  }
  return next;
}
