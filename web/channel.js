// Pairing with a phone, and the sealed channel to it afterwards. The 24 recovery words never come here:
// this browser makes its own device key, and the phone approves it.

const APPLICATION = 'chat.haydn.account.v1';
const DEPLOYMENT = 'ba3ba07ff2d7a05eb3dc5db259451a82a20d00ac9a3eeed3980d1cef3ec8fb80';
const TO_PHONE = 'haydn.companion.v1|to-phone';
const TO_BROWSER = 'haydn.companion.v1|to-browser';
const utf8 = new TextEncoder();

export const randomHex = (bytes) => toHex(crypto.getRandomValues(new Uint8Array(bytes)));
const toHex = (bytes) => Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
const fromHex = (hex) => Uint8Array.from(hex.match(/../g), (pair) => parseInt(pair, 16));
const isHex = (value, length) => typeof value === 'string' && value.length === length && /^[0-9a-f]+$/.test(value);

/** Reads `haydn://link/<session>?r=<relay>#k=<key>&a=<account>`. */
export function parseLink(raw) {
  const match = /^haydn:\/\/link\/([0-9a-f]{32})\?r=([^#&]+)#(.+)$/i.exec(raw.trim());
  if (!match) throw new Error('That isn’t a Haydn link. Copy it again from your phone.');
  const secrets = new URLSearchParams(match[3]);
  const link = { session: match[1].toLowerCase(), key: secrets.get('k')?.toLowerCase(), account: secrets.get('a')?.toLowerCase() };
  const relay = new URL(decodeURIComponent(match[2]));
  if (!isHex(link.key, 64) || !isHex(link.account, 64) || !/^https?:$/.test(relay.protocol)) {
    throw new Error('That link is incomplete. Copy it again from your phone.');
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
  // Linking makes no SDK network calls, but the worker requires a route. `.invalid` never resolves.
  await sdk.start({ wasmUrl: new URL('./vendor/coppice/coppice-client.wasm', import.meta.url).href,
    routes: { servers: { ['11'.repeat(32)]: 'https://unused.invalid' } } });
  return { sdk, stop: async () => { await sdk.stop().catch(() => {}); worker.terminate(); } };
}

const okValue = (reply) => {
  if (reply?.status !== 0 || !reply.value?.ok) throw new Error('This browser couldn’t create its key. Reload and try again.');
  return reply.value.ok;
};

/** Makes this browser's own device key, asks the phone to approve it and returns the saved link. */
export async function pair(rawLink, label, onWaiting) {
  const link = parseLink(rawLink);
  await navigator.storage?.persist?.();
  const found = await fetch(`${link.relay}/v1/accounts/${link.account}/statements/latest`, { credentials: 'omit' });
  if (!found.ok) throw new Error('Couldn’t reach your account’s server. Try again.');
  const { public_key: publicKey } = await found.json();
  const { sdk, stop } = await startSdk();
  try {
    const slot = randomHex(32);
    const config = { version: 1, application: APPLICATION, deployment: DEPLOYMENT };
    const opened = await sdk.open('account', slot, { ...config, mode: { kind: 'create_device', public_key: publicKey } });
    okValue(opened);
    const status = okValue(await sdk.call(opened.handle, { op: 'status' }));
    // The SDK derives the account ID from the server's key. It must be the one in the phone's link.
    if (status.account !== link.account) throw new Error('The server returned a different account. Don’t continue.');

    const [requestKey, replyKey] = await Promise.all([
      deriveKey(link.key, link.session, 'haydn.pairing.req.v1', ['encrypt']),
      deriveKey(link.key, link.session, 'haydn.pairing.resp.v1', ['decrypt']),
    ]);
    const bind = (name) => `${name}|${link.session}|${link.account}`;
    const url = `${link.relay}/v1/pairing/${link.session}`;
    const sent = await fetch(url, {
      method: 'POST', credentials: 'omit', headers: { 'content-type': 'application/octet-stream' },
      body: await seal(requestKey, bind('haydn.pairing.req.v1'), {
        v: 1, device_label: label.trim() || 'Browser', device_id_hex: status.device_id, authorized_device_json: JSON.stringify(status.device),
      }),
    });
    if (sent.status === 409) throw new Error('That link was already used. Make a new one on your phone.');
    if (!sent.ok) throw new Error('The server refused the request. Make a new link on your phone.');
    onWaiting(status.device_id.slice(0, 12).match(/.{4}/g).join(' '));

    const reply = await waitForReply(`${url}/reply`);
    const answer = await open(replyKey, bind('haydn.pairing.resp.v1'), reply);
    if (answer.status !== 'authorized') throw new Error('Your phone declined this browser.');
    if (answer.account_id_hex !== link.account || !isHex(answer.channel_key_hex, 64) || !isHex(answer.channel_token_hex, 64)) {
      throw new Error('Your phone needs a newer version of Haydn.');
    }
    // Fails unless the account signed this statement and it lists this browser's key.
    const statement = JSON.parse(answer.statement_json);
    okValue(await sdk.call(opened.handle, { op: 'observe', statement }));
    if (!statement.devices.some((device) => device.public_key === status.device.public_key)) {
      throw new Error('Your phone didn’t approve this browser.');
    }
    // The saved keys cannot be read back out of the browser, only used.
    return {
      relay: link.relay, account: link.account, slot, token: answer.channel_token_hex, cursor: 0,
      toPhone: await deriveKey(answer.channel_key_hex, answer.channel_token_hex, TO_PHONE, ['encrypt']),
      toBrowser: await deriveKey(answer.channel_key_hex, answer.channel_token_hex, TO_BROWSER, ['decrypt']),
    };
  } finally {
    await stop();
  }
}

async function waitForReply(url) {
  const deadline = Date.now() + 5 * 60_000;
  while (Date.now() < deadline) {
    await new Promise((resolve) => setTimeout(resolve, 1_500));
    const response = await fetch(url, { credentials: 'omit' }).catch(() => null);
    if (response?.ok) return new Uint8Array(await response.arrayBuffer());
  }
  throw new Error('The link expired. Make a new one on your phone.');
}

/** The sealed, unordered-safe channel to the phone. `onUpdate` receives updates in order. */
export class PhoneChannel {
  constructor(link, { onUpdate, onRestart, onPhone }) {
    Object.assign(this, { link, onUpdate, onRestart, onPhone, stopped: false, heard: 0, asked: 0 });
  }

  headers() {
    return { 'x-haydn-companion-token': this.link.token, 'content-type': 'application/octet-stream' };
  }

  async post(type, fields = {}) {
    const body = await seal(this.link.toPhone, TO_PHONE, { v: 1, epoch: this.epoch ?? randomHex(16), type, at: Date.now() + (this.skew ?? 0), ...fields });
    const response = await fetch(`${this.link.relay}/v1/companion/phone`, { method: 'POST', credentials: 'omit', headers: this.headers(), body });
    if (!response.ok) throw new Error('unavailable');
  }

  /** Asks the phone for everything again, after opening or after a lost message. */
  async hello() {
    this.epoch = randomHex(16);
    this.next = 1;
    this.asked = Date.now();
    this.onRestart();
    await this.post('hello');
  }

  async run() {
    while (!this.stopped) {
      try {
        const now = Date.now();
        if (!this.epoch || (!this.heard && now - this.asked > 30_000)) await this.hello();
        else if (now - this.asked > 10_000) { this.asked = now; await this.post('ping'); }
        const response = await fetch(`${this.link.relay}/v1/companion/browser?after=${this.link.cursor}`, { credentials: 'omit', headers: this.headers() });
        if (!response.ok) throw new Error('unavailable');
        for (const { seq, data } of await response.json()) {
          this.link.cursor = seq;
          const update = await open(this.link.toBrowser, TO_BROWSER, Uint8Array.from(atob(data), (c) => c.charCodeAt(0))).catch(() => null);
          if (!update || update.epoch !== this.epoch) continue;
          this.skew = update.now - Date.now();
          if (update.n !== this.next) { await this.hello(); break; }
          this.next++;
          this.heard = Date.now();
          this.onUpdate(update);
        }
        this.onPhone(Date.now() - this.heard < 30_000);
      } catch {
        this.onPhone(false);
      }
      await new Promise((resolve) => setTimeout(resolve, 1_000));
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
      transaction.onerror = () => reject(transaction.error);
    });
  } finally {
    db.close();
  }
}

export const loadLink = () => transact('readonly', (store) => store.get('current'));
export const saveLink = (link) => transact('readwrite', (store) => store.put(link, 'current'));

/** Deletes the link and this browser's device key. */
export async function eraseLink() {
  await transact('readwrite', (store) => store.delete('current'));
  for (const name of ['coppice-keyring', 'coppice-keyring-approvals']) indexedDB.deleteDatabase(name);
  const root = await navigator.storage.getDirectory();
  await root.removeEntry('coppice', { recursive: true }).catch(() => {});
}
