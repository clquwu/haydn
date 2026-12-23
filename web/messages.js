// Messages typed here until the phone has them, and the clean-up of expired ones. Nothing here touches the page.

const RETRY_MS = 8_000;
const utf8 = new TextEncoder();
const bytes = (text) => utf8.encode(text).length;

/** What fits into one message on the phone. A group's messages travel inside other messages, so there is less room. */
export const tooLong = (text, group) =>
  bytes(text) > 28 * 1024 || bytes(JSON.stringify(text)) > (group ? 7_700 : 32_000);

export class Outbox {
  /** id -> {chat, text, at, tried, state}, where state is `waiting`, `failed` or `sent`. */
  #messages = new Map();

  add(id, chat, text, at) {
    this.#messages.set(id, { chat, text, at, tried: 0, state: 'waiting' });
  }

  get(id) { return this.#messages.get(id); }
  delete(id) { this.#messages.delete(id); }

  /** Puts back what an earlier page left behind. */
  restore(saved) {
    for (const { id, chat, text, at, state } of saved) if (!this.#messages.has(id)) this.#messages.set(id, { chat, text, at, tried: 0, state });
  }

  /** What has to survive a reload: everything the phone has not taken yet. */
  toSave() {
    return [...this.#messages].filter(([, m]) => m.state !== 'sent').map(([id, { chat, text, at, state }]) => ({ id, chat, text, at, state }));
  }

  of(chat) {
    return [...this.#messages].filter(([, m]) => m.chat === chat).map(([id, m]) => ({ id, ...m }));
  }

  /** The IDs to send again now. */
  due(now) {
    return [...this.#messages].filter(([, m]) => m.state === 'waiting' && now - m.tried > RETRY_MS).map(([id]) => id);
  }

  /** The phone's answer. After a yes the message is only shown until the phone's own copy arrives. */
  answered(id, ok) {
    const message = this.#messages.get(id);
    if (message) message.state = ok ? 'sent' : 'failed';
  }

  retry(id) {
    const message = this.#messages.get(id);
    if (message) Object.assign(message, { state: 'waiting', tried: 0 });
  }

  /** The phone sent `chats`, and `order` names every chat there still is. */
  update(chats, order) {
    const shown = new Set(chats.flatMap((chat) => chat.messages.map((message) => message.id)));
    const fresh = new Set(chats.map((chat) => chat.id));
    const existing = new Set(order);
    for (const [id, m] of this.#messages) {
      if (shown.has(id) || !existing.has(m.chat) || (m.state === 'sent' && fresh.has(m.chat))) this.#messages.delete(id);
    }
  }
}

/** Keeps what a reload would lose in a `store` with `load` and `save`, one save after the other. */
export class Keeper {
  #outbox;
  #store;
  #saved;
  #opened;
  #saving = new Promise((resolve) => { this.#opened = resolve; });

  constructor(outbox, store) {
    this.#outbox = outbox;
    this.#store = store;
  }

  /** Puts back what an earlier page left behind. Until then nothing is saved, because that would replace it. */
  async open() {
    const waiting = await this.#store.load().catch(() => []);
    this.#saved = JSON.stringify(waiting);
    this.#outbox.restore(waiting);
    this.#opened();
    await this.keep();
  }

  keep() {
    this.#saving = this.#saving.then(async () => {
      const messages = this.#outbox.toSave();
      const now = JSON.stringify(messages);
      if (now === this.#saved) return;
      await this.#store.save(messages);
      this.#saved = now;
    }).catch(() => {}); // They still go out while this page is open.
    return this.#saving;
  }
}

/** Removes expired messages from `chats` and returns when the next one expires. `now` is the phone's time. */
export function dropExpired(chats, now) {
  let next = Infinity;
  for (const chat of chats) {
    let expired = false;
    for (const message of chat.messages) {
      const { expires, quote_expires: quoteExpires } = message;
      if (quoteExpires && quoteExpires <= now) delete message.quote;
      else if (quoteExpires) next = Math.min(next, quoteExpires);
      if (!expires) continue;
      if (expires <= now) expired = true;
      else next = Math.min(next, expires);
    }
    if (expired) chat.messages = chat.messages.filter((message) => !message.expires || message.expires > now);
  }
  return next;
}
