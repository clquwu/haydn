import assert from 'node:assert/strict';
import { afterEach, test } from 'node:test';
import { LinkError, PhoneChannel, parseLink, waitForReply } from '../channel.js';

const realFetch = globalThis.fetch;
afterEach(() => { globalThis.fetch = realFetch; });

/** A server that takes the request and never answers. */
const hang = (_url, { signal }) => new Promise((_, reject) => {
  // Node would exit while only a timed-out signal is left to wait for.
  const alive = setInterval(() => {}, 1_000);
  signal.addEventListener('abort', () => { clearInterval(alive); reject(signal.reason); });
});

const utf8 = new TextEncoder();
const key = () => crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt']);
const newLink = async () => ({ relay: 'https://relay.example', account: 'a', token: 't', cursor: 0, toPhone: await key(), toBrowser: await key() });

async function sealed(link, update) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const additionalData = utf8.encode('haydn.companion.v1|to-browser');
  const body = await crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData }, link.toBrowser, utf8.encode(JSON.stringify(update)));
  return Buffer.concat([iv, new Uint8Array(body)]).toString('base64');
}

test('broken links are explained', () => {
  const link = `haydn://link/${'a'.repeat(32)}?r=https%3A%2F%2Frelay.example#k=${'b'.repeat(64)}&a=${'c'.repeat(64)}`;
  assert.equal(parseLink(` ${link}\n`).relay, 'https://relay.example');
  for (const bad of ['https://example.com', link.replace('https%3A', '%E0%A4'), link.replace('b'.repeat(64), 'b')]) {
    assert.throws(() => parseLink(bad), LinkError);
  }
});

test('waiting for the phone ends on time, even if the server never answers', async () => {
  globalThis.fetch = hang;
  const start = Date.now();
  await assert.rejects(waitForReply('https://relay.example', start + 150, 1), /expired/);
  assert.ok(Date.now() - start < 2_000);
});

test('the answer is asked for again when the connection drops halfway', async () => {
  let tries = 0;
  globalThis.fetch = async () => {
    if (++tries === 1) throw new TypeError('Failed to fetch');
    if (tries === 2) return { ok: true, arrayBuffer: async () => { throw new TypeError('network error'); } };
    return new Response(new Uint8Array([1, 2]));
  };
  assert.deepEqual([...await waitForReply('https://relay.example', Date.now() + 5_000, 1)], [1, 2]);
});

test('saying goodbye gives up quickly', async () => {
  globalThis.fetch = hang;
  await assert.rejects(new PhoneChannel(await newLink(), {}).post('bye', {}, 50));
});

test('a message the server refuses is not tried forever', async () => {
  const channel = new PhoneChannel(await newLink(), {});
  globalThis.fetch = async () => new Response(null, { status: 400 });
  await assert.rejects(channel.post('send'), { refused: true });
  globalThis.fetch = async () => new Response(null, { status: 429 });
  await assert.rejects(channel.post('send'), { refused: false });
});

test('a server that is down is asked less and less, and again at once when it is worth it', async () => {
  const pauses = [];
  let up = false;
  const channel = new PhoneChannel(await newLink(), { onUpdate: () => {}, onPhone: () => {}, onRemoved: () => {} });
  globalThis.fetch = async () => {
    if (!up) throw new TypeError('Failed to fetch');
    return Response.json([]);
  };
  channel.pause = async (ms) => {
    pauses.push(ms);
    up = pauses.length >= 10;
    if (pauses.length === 12) channel.stop();
  };
  await channel.run();
  assert.ok(pauses[0] <= 1_000);
  assert.ok(pauses.slice(6, 10).every((ms) => ms >= 15_000 && ms <= 30_000), String(pauses));
  assert.equal(pauses.at(-1), 1_000);

  const waiting = PhoneChannel.prototype.pause.call(channel, 60_000);
  channel.wake();
  await waiting;
});

test('the phone’s clock counts, and a goodbye counts at any time', async () => {
  const link = await newLink();
  const seen = [];
  let polls = 0;
  let channel;
  await new Promise((removed) => {
    channel = new PhoneChannel(link, { onUpdate: (update) => seen.push(update.type), onPhone: () => {}, onRemoved: removed });
    channel.checked = Date.now();
    globalThis.fetch = async (url) => {
      if (!url.includes('/browser?')) return new Response(null, { status: 201 });
      const updates = ++polls === 1
        ? [{ type: 'pong', epoch: 'old', n: 1, now: 1 }, { type: 'pong', epoch: channel.epoch, n: 1, now: Date.now() + 300_000 }]
        : [{ type: 'bye', epoch: 'before the page was opened', n: 9 }, { type: 'chats', epoch: channel.epoch, n: 2 }];
      return Response.json(await Promise.all(updates.map(async (update, i) => ({ seq: polls * 10 + i, data: await sealed(link, update) }))));
    };
    channel.run();
  });
  assert.deepEqual(seen, ['pong']);
  assert.ok(Math.abs(channel.now() - Date.now() - 300_000) < 1_000);
});
