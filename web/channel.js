// Pairing with a phone, and the sealed channel to it afterwards. The 24 recovery words never come here:
// this browser makes its own device key, and the phone approves it.

const APPLICATION = 'chat.haydn.account.v1';
const DEPLOYMENT = 'ba3ba07ff2d7a05eb3dc5db259451a82a20d00ac9a3eeed3980d1cef3ec8fb80';
const TO_PHONE = 'haydn.companion.v1|to-phone';
const TO_BROWSER = 'haydn.companion.v1|to-browser';
const PAIRING_MS = 5 * 60_000;
const utf8 = new TextEncoder();

/** An error whose text is meant for the person linking. */
export class LinkError extends Error {}

/** Every request gives up after `ms`, so a connection that hangs can't hold up what comes after it. */
const request = (url, ms, options) => fetch(url, { credentials: 'omit', signal: AbortSignal.timeout(Math.max(1, ms)), ...options });

/** A server that is broken or hostile must not fill the tab's memory. */
async function readBlob(response, most) {
  const parts = [];
  let size = 0;
  for (const reader = response.body.getReader(); ;) {
    const { done, value } = await reader.read();
    if (done) break;
    size += value.length;
    if (size > most) { await reader.cancel().catch(() => {}); throw new Error('too long'); }
    parts.push(value);
  }
  return new Blob(parts);
}

export const readJson = async (response, most = 8 * 1024 * 1024) => JSON.parse(await (await readBlob(response, most)).text());

export const randomHex = (bytes) => toHex(crypto.getRandomValues(new Uint8Array(bytes)));
const toHex = (bytes) => Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
const fromHex = (hex) => Uint8Array.from(hex.match(/../g), (pair) => parseInt(pair, 16));
const isHex = (value, length) => typeof value === 'string' && value.length === length && /^[0-9a-f]+$/.test(value);

/** Reads `haydn://link/<session>?r=<relay>#k=<key>&a=<account>`. */
export function parseLink(raw) {
  const match = /^haydn:\/\/link\/([0-9a-f]{32})\?r=([^#&]+)#(.+)$/i.exec(raw.trim());
  if (!match) throw new LinkError('That isn’t a Haydn link. Copy it again from your phone.');
  const secrets = new URLSearchParams(match[3]);
  const link = { session: match[1].toLowerCase(), key: secrets.get('k')?.toLowerCase(), account: secrets.get('a')?.toLowerCase() };
  let relay = null;
  try { relay = new URL(decodeURIComponent(match[2])); } catch { /* Reported below. */ }
  if (!isHex(link.key, 64) || !isHex(link.account, 64) || !/^https?:$/.test(relay?.protocol)) {
    throw new LinkError('That link is incomplete. Copy it again from your phone.');
  }
  return { ...link, relay: relay.origin };
}

async function deriveKey(secretHex, salt, info, usages) {
  const base = await crypto.subtle.importKey('raw', fromHex(secretHex), 'HKDF', false, ['deriveKey']);
  return crypto.subtle.deriveKey(
    { name: 'HKDF', hash: 'SHA-256', salt: utf8.encode(salt), info: utf8.encode(info) },
    base, { name: 'AES-GCM', length: 256 }, false, usages,
  );
}

async function seal(key, aad, value) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const sealed = await crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData: utf8.encode(aad) }, key, utf8.encode(JSON.stringify(value)));
  const out = new Uint8Array(12 + sealed.byteLength);
  out.set(iv);
  out.set(new Uint8Array(sealed), 12);
  return out;
}

/** 20 times faster than `Uint8Array.from` with a function, which counts when the phone sends all chats. */
function fromBase64(text) {
  const binary = atob(text);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return bytes;
}

async function open(key, aad, bytes) {
  const plain = await crypto.subtle.decrypt(
    { name: 'AES-GCM', iv: bytes.slice(0, 12), additionalData: utf8.encode(aad) }, key, bytes.slice(12),
  );
  return JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(plain));
}

async function startSdk() {
  const { connectCoppiceWorker } = await import('./vendor/coppice/connect.mjs');
  const worker = new Worker(new URL('./vendor/coppice/worker.mjs', import.meta.url), { type: 'module' });
  const sdk = connectCoppiceWorker(worker);
  try {
    // Linking makes no SDK network calls, but the worker requires a route. `.invalid` never resolves.
    await sdk.start({ wasmUrl: new URL('./vendor/coppice/coppice-client.wasm', import.meta.url).href,
      routes: { servers: { ['11'.repeat(32)]: 'https://unused.invalid' } } });
  } catch (error) {
    worker.terminate();
    throw error;
  }
  return { sdk, stop: async () => { await sdk.stop().catch(() => {}); worker.terminate(); } };
}

const okValue = (reply) => {
  if (reply?.status !== 0 || !reply.value?.ok) throw new LinkError('This browser couldn’t create its key. Reload and try again.');
  return reply.value.ok;
};

const latestStatement = async (relay, account, ms) => {
  const found = await request(`${relay}/v1/accounts/${account}/statements/latest`, ms);
  if (!found.ok) throw new LinkError('Couldn’t reach your account’s server. Try again.');
  return readJson(found);
};

/**
 * Whether the account has removed this browser. Only the account itself can say so: the server can't make up a
 * signature, or pass off a list from before this browser was added.
 */
export async function wasRemoved(link) {
  const statement = await latestStatement(link.relay, link.account, 10_000);
  if (!link.device || statement.devices.some((device) => device.public_key === link.device)) return false;
  const { sdk, stop } = await startSdk();
  try {
    const context = { application: APPLICATION, deployment: DEPLOYMENT, account: link.account, statement };
    return okValue(await sdk.identity({ op: 'verify_statement', context, previous: null })).revision > link.revision;
  } finally {
    await stop();
  }
}

/** Adds what links from older versions don't have yet. If that fails, it is tried again at the next start. */
export async function completeLink(link) {
  if (link.device) return;
  const { sdk, stop } = await startSdk();
  try {
    const config = { version: 1, application: APPLICATION, deployment: DEPLOYMENT, mode: { kind: 'existing', account: link.account } };
    const status = okValue(await sdk.call((await sdk.open('account', link.slot, config)).handle, { op: 'status' }));
    await addToLink(link, { device: status.device.public_key, revision: status.revision });
  } finally {
    await stop();
  }
}

/** Makes this browser's own device key, asks the phone to approve it and returns the saved link. */
export async function pair(rawLink, label, onWaiting) {
  const link = parseLink(rawLink);
  await navigator.storage?.persist?.();
  const { public_key: publicKey } = await latestStatement(link.relay, link.account, 20_000);
  const { sdk, stop } = await startSdk();
  try {
    const slot = randomHex(32);
    const config = { version: 1, application: APPLICATION, deployment: DEPLOYMENT };
    const opened = await sdk.open('account', slot, { ...config, mode: { kind: 'create_device', public_key: publicKey } });
    okValue(opened);
    const status = okValue(await sdk.call(opened.handle, { op: 'status' }));
    // The SDK derives the account ID from the server's key. It must be the one in the phone's link.
    if (status.account !== link.account) throw new LinkError('The server returned a different account. Don’t continue.');

    const [requestKey, replyKey] = await Promise.all([
      deriveKey(link.key, link.session, 'haydn.pairing.req.v1', ['encrypt']),
      deriveKey(link.key, link.session, 'haydn.pairing.resp.v1', ['decrypt']),
    ]);
    const bind = (name) => `${name}|${link.session}|${link.account}`;
    const url = `${link.relay}/v1/pairing/${link.session}`;
    const deadline = performance.now() + PAIRING_MS;
    const sent = await request(url, 20_000, {
      method: 'POST', headers: { 'content-type': 'application/octet-stream' },
      body: await seal(requestKey, bind('haydn.pairing.req.v1'), {
        v: 1, device_label: label.trim() || 'Browser', device_id_hex: status.device_id, authorized_device_json: JSON.stringify(status.device),
      }),
    });
    if (sent.status === 409) throw new LinkError('That link was already used. Make a new one on your phone.');
    if (!sent.ok) throw new LinkError('The server refused the request. Make a new link on your phone.');
    onWaiting(status.device_id.slice(0, 12).match(/.{4}/g).join(' '));

    const reply = await waitForReply(`${url}/reply`, deadline);
    const answer = await open(replyKey, bind('haydn.pairing.resp.v1'), reply);
    if (answer.status !== 'authorized') throw new LinkError('Your phone declined this browser.');
    if (answer.account_id_hex !== link.account || !isHex(answer.channel_key_hex, 64) || !isHex(answer.channel_token_hex, 64)) {
      throw new LinkError('Your phone needs a newer version of Haydn.');
    }
    // Fails unless the account signed this statement and it lists this browser's key.
    const statement = JSON.parse(answer.statement_json);
    okValue(await sdk.call(opened.handle, { op: 'observe', statement }));
    if (!statement.devices.some((device) => device.public_key === status.device.public_key)) {
      throw new LinkError('Your phone didn’t approve this browser.');
    }
    // The saved keys cannot be read back out of the browser, only used.
    return {
      relay: link.relay, account: link.account, slot, token: answer.channel_token_hex, cursor: 0,
      device: status.device.public_key, revision: statement.revision, storage: await storageKey(),
      toPhone: await deriveKey(answer.channel_key_hex, answer.channel_token_hex, TO_PHONE, ['encrypt']),
      toBrowser: await deriveKey(answer.channel_key_hex, answer.channel_token_hex, TO_BROWSER, ['decrypt']),
    };
  } finally {
    await stop();
  }
}

export async function waitForReply(url, deadline, pause = 1_500) {
  for (;;) {
    await new Promise((resolve) => setTimeout(resolve, pause));
    const left = Math.ceil(deadline - performance.now());
    if (left <= 0) throw new LinkError('The link expired. Make a new one on your phone.');
    try {
      const response = await request(url, Math.min(left, 20_000));
      if (response.ok) return new Uint8Array(await (await readBlob(response, 1024 * 1024)).arrayBuffer());
    } catch {
      // The connection dropped. The answer may still be there.
    }
  }
}

/** How long to wait after so many failures in a row. The random part keeps browsers from all coming back at once. */
const pauseAfter = (failures) => Math.min(30_000, 1_000 * 2 ** (failures - 1)) * (0.5 + Math.random() / 2);

/**
 * The sealed, unordered-safe channel to the phone. `onUpdate` receives updates in order.
 * How long something took is measured with `performance.now()`, because somebody may set the computer's clock meanwhile.
 */
export class PhoneChannel {
  constructor(link, { onUpdate, onPhone, onRemoved, hidden = () => false }) {
    Object.assign(this, { link, onUpdate, onPhone, onRemoved, hidden, stopped: false, heard: -Infinity, asked: -Infinity, checked: -Infinity, skew: null, busy: performance.now() });
  }

  /** The phone's time, as far as it is known. */
  now() { return Date.now() + (this.skew ?? 0); }

  /**
   * The phone wrote its time `sent` into an update that may have waited long, so its clock is at least that far ahead of
   * this one. Nor can it be further ahead than if it had answered at once, which shows when somebody sets a clock back.
   */
  hearTime(sent) {
    const ahead = sent - Date.now();
    this.skew = Math.min(Math.max(this.skew ?? -Infinity, ahead), ahead + performance.now() - this.greeted);
  }

  headers() {
    return { 'x-haydn-companion-token': this.link.token, 'content-type': 'application/octet-stream' };
  }

  async post(type, fields = {}, ms = 20_000) {
    const body = await seal(this.link.toPhone, TO_PHONE, { v: 1, epoch: this.epoch ?? randomHex(16), type, at: this.now(), ...fields });
    // Somebody may have unlinked this browser while a message was still being saved.
    if (this.stopped && type !== 'bye') throw new Error('stopped');
    const response = await request(`${this.link.relay}/v1/companion/phone`, ms, { method: 'POST', headers: this.headers(), body });
    // Trying again helps when the server is busy or gone, but not when it refuses this very message.
    if (!response.ok) throw Object.assign(new Error('unavailable'), { refused: response.status === 400 || response.status === 413 });
  }

  /** Asks the phone for everything again, after opening or after a lost message. */
  async hello() {
    this.epoch = randomHex(16);
    this.next = 1;
    this.asked = this.greeted = performance.now();
    await this.post('hello');
  }

  /** Asks for news now, and often for the next minute. */
  wake() {
    this.busy = performance.now();
    this.resume?.();
  }

  /** Somebody is at this page. */
  used() { if (performance.now() - this.busy > 30_000) this.wake(); }

  /** How long to wait before asking again. The phone starts over with a browser that it hasn't heard for 150 seconds. */
  idle() {
    const now = performance.now();
    const away = now - this.heard > 30_000;
    if (this.hidden()) return away ? 30_000 : 10_000;
    if (now - this.busy < 60_000) return 1_000;
    return away ? 5_000 : 3_000;
  }

  pause(ms) {
    return new Promise((resolve) => {
      const timer = setTimeout(resolve, ms);
      this.resume = () => { clearTimeout(timer); resolve(); };
    });
  }

  async run() {
    let failures = 0;
    const started = performance.now();
    while (!this.stopped) {
      try {
        const now = performance.now();
        // Before the first question to the phone, and again whenever the phone stays silent.
        if (now - this.heard > 30_000 && now - this.checked > 60_000) {
          this.checked = now;
          if (await wasRemoved(this.link).catch(() => false)) return this.onRemoved();
        }
        if (!this.epoch) await this.hello();
        else if (now - this.asked > 10_000) { this.asked = now; await this.post('ping'); }
        const response = await request(`${this.link.relay}/v1/companion/browser?after=${this.link.cursor}`, 20_000, { headers: this.headers() });
        if (!response.ok) throw new Error('unavailable');
        for (const { seq, data } of await readJson(response)) {
          if (this.stopped) return;
          this.link.cursor = seq;
          // The phone sends the same bytes again when it didn't hear that they had arrived.
          if (data === this.last) continue;
          const update = await open(this.link.toBrowser, TO_BROWSER, fromBase64(data)).catch(() => null);
          // The phone says goodbye once, when it removes this browser, so it counts at any time.
          if (update?.type === 'bye') return this.onRemoved();
          if (!update || update.epoch !== this.epoch) continue;
          if (update.now) this.hearTime(update.now);
          if (update.n !== this.next) { await this.hello(); break; }
          this.next++;
          this.last = data;
          this.heard = performance.now();
          if (update.type !== 'pong') this.busy = this.heard;
          this.onUpdate(update);
        }
        // Give the phone a moment to answer at the start before saying it can't be reached.
        if (!this.stopped && (this.heard > 0 || performance.now() - started > 10_000)) this.onPhone(performance.now() - this.heard < 30_000);
        failures = 0;
      } catch {
        failures++;
        if (!this.stopped) this.onPhone(false);
      }
      await this.pause(failures ? pauseAfter(failures) : this.idle());
    }
  }

  stop() { this.stopped = true; }
}

// The link is saved in IndexedDB, which can hold keys that scripts cannot export.
const database = () => new Promise((resolve, reject) => {
  const request = indexedDB.open('haydn', 1);
  request.onupgradeneeded = () => request.result.createObjectStore('link');
  request.onsuccess = () => resolve(request.result);
  request.onerror = () => reject(request.error);
});

async function transact(mode, action) {
  const db = await database();
  try {
    return await new Promise((resolve, reject) => {
      const transaction = db.transaction('link', mode);
      const request = action(transaction.objectStore('link'));
      transaction.oncomplete = () => resolve(request.result);
      transaction.onerror = transaction.onabort = () => reject(transaction.error);
    });
  } finally {
    db.close();
  }
}

/** Saves `fields` with the link, and only then adds them to it. */
async function addToLink(link, fields) {
  const saved = await transact('readwrite', (store) => {
    const request = store.get('current');
    request.onsuccess = () => { if (request.result?.token === link.token) store.put({ ...request.result, ...fields }, 'current'); };
    return request;
  });
  // Another tab may just have unlinked this browser, or linked it again.
  if (saved?.token !== link.token) throw new Error('unlinked');
  Object.assign(link, fields);
}

export const loadLink = () => transact('readonly', (store) => store.get('current'));
/** Saves a new link, and nothing of an earlier one stays. */
export const saveLink = (link) => transact('readwrite', (store) => { store.clear(); return store.put(link, 'current'); });

// Messages the phone has not taken yet are kept too, sealed with a key that scripts cannot export either.
const WAITING = 'haydn.browser.waiting.v1';
const storageKey = () => crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt']);

export async function saveWaiting(link, messages) {
  const sealed = messages.length ? await seal(link.storage, WAITING, messages) : null;
  const saved = await transact('readwrite', (store) => {
    const saved = store.get('current');
    saved.onsuccess = () => {
      // Another tab may just have unlinked this browser, or linked it again. That link could never open these.
      if (saved.result?.token !== link.token) return;
      if (sealed) store.put(sealed, 'waiting'); else store.delete('waiting');
    };
    return saved;
  });
  if (saved?.token !== link.token) throw new Error('unlinked');
}

/** The saved messages are there but don't open. */
export class UnreadableError extends Error {}

/** Nothing is saved before this has worked once, so a key that couldn't be saved never seals anything, and what doesn't open is never replaced. */
export async function loadWaiting(link) {
  if (!link.storage) await addToLink(link, { storage: await storageKey() }); // From an older version.
  const sealed = await transact('readonly', (store) => store.get('waiting'));
  return sealed ? open(link.storage, WAITING, sealed).catch(() => { throw new UnreadableError(); }) : [];
}

const deleteDatabase = (name) => new Promise((resolve, reject) => {
  // It waits for whatever still has the database open, like a worker that is just ending.
  const timer = setTimeout(() => reject(new Error(`${name} is in use`)), 3_000);
  const request = indexedDB.deleteDatabase(name);
  request.onsuccess = () => { clearTimeout(timer); resolve(); };
  request.onerror = () => { clearTimeout(timer); reject(request.error); };
});

async function deleteFiles(tries = 6) {
  try {
    await (await navigator.storage.getDirectory()).removeEntry('coppice', { recursive: true });
  } catch (error) {
    if (error.name === 'NotFoundError') return;
    if (tries === 1) throw error;
    // The worker may be just ending here too.
    await new Promise((resolve) => setTimeout(resolve, 500));
    await deleteFiles(tries - 1);
  }
}

/**
 * Deletes the link, the messages waiting for the phone and this browser's device key. Fails if any of it is still there.
 * With `link`, nothing happens if another tab has linked this browser again since.
 */
export async function eraseLink(link) {
  await transact('readwrite', (store) => {
    const saved = store.get('current');
    saved.onsuccess = () => {
      if (link && saved.result && saved.result.token !== link.token) return;
      store.clear();
      store.put(true, 'erasing');
    };
    return saved;
  });
  await finishErasing();
}

/** Goes on where `eraseLink` failed or was cut off, before this browser is linked again. */
export async function finishErasing() {
  if (!await transact('readonly', (store) => store.get('erasing'))) return;
  await Promise.all([...['coppice-keyring', 'coppice-keyring-approvals'].map(deleteDatabase), deleteFiles()]);
  await transact('readwrite', (store) => store.delete('erasing'));
}
