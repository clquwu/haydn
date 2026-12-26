import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { afterEach, test } from 'node:test';
import { LinkError, PhoneChannel, UnreadableError, eraseLink, finishErasing, loadLink, loadWaiting, parseLink, readJson, saveLink, saveWaiting, waitForReply, wasRemoved } from '../channel.js';
import { Keeper, Outbox } from '../messages.js';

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

/** Time only goes on with `t.mock.timers.tick`. Returns a function that sets the computer's clock by so many ms, as a person can. */
function mockClock(t, now) {
  t.mock.timers.enable({ apis: ['Date'], now });
  let set = 0;
  t.mock.method(performance, 'now', () => Date.now() - set);
  return (ms) => { set += ms; t.mock.timers.setTime(Date.now() + ms); };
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
  const start = performance.now();
  await assert.rejects(waitForReply('https://relay.example', start + 150, 1), /expired/);
  assert.ok(performance.now() - start < 2_000);
});

test('the answer is asked for again when the connection drops halfway', async () => {
  let tries = 0;
  globalThis.fetch = async () => {
    if (++tries === 1) throw new TypeError('Failed to fetch');
    if (tries === 2) return new Response(new ReadableStream({ start(answer) { answer.error(new TypeError('network error')); } }));
    return new Response(new Uint8Array([1, 2]));
  };
  assert.deepEqual([...await waitForReply('https://relay.example', performance.now() + 5_000, 1)], [1, 2]);
});

test('setting the clock back does not make the wait longer', async (t) => {
  const set = mockClock(t, 10_000_000);
  const deadline = performance.now() + 60_000;
  set(-3_600_000);
  globalThis.fetch = async () => { t.mock.timers.tick(30_000); return new Response(null, { status: 404 }); };
  await assert.rejects(waitForReply('https://relay.example', deadline, 1), /expired/);
});

test('an endless answer to a link is cut off', async () => {
  let sent = 0;
  globalThis.fetch = async () => new Response(new ReadableStream({ pull(answer) { sent++; answer.enqueue(new Uint8Array(64 * 1024)); } }));
  await assert.rejects(waitForReply('https://relay.example', performance.now() + 20, 10), /expired/);
  assert.ok(sent < 100, `${sent} pieces were read`);
});

test('saying goodbye gives up quickly', async () => {
  globalThis.fetch = hang;
  await assert.rejects(new PhoneChannel(await newLink(), {}).post('bye', {}, 50));
});

test('after unlinking only the goodbye still goes out', async (t) => {
  const before = globalThis.fetch;
  t.after(() => { globalThis.fetch = before; });
  let sent = 0;
  globalThis.fetch = async () => { sent += 1; return new Response('', { status: 200 }); };
  const channel = new PhoneChannel(await newLink(), {});
  const underWay = channel.post('send', { id: '1' });
  channel.stop();
  await assert.rejects(underWay);
  await assert.rejects(channel.post('send', { id: '2' }));
  assert.equal(sent, 0);
  await channel.post('bye');
  assert.equal(sent, 1);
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
    channel.checked = performance.now();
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

test('an update that arrives twice is shown once, and a gap or another update with its number starts over', async () => {
  const link = await newLink();
  const seen = [];
  const channel = new PhoneChannel(link, { onUpdate: (update) => seen.push(update.id), onPhone: () => {}, onRemoved: () => {} });
  channel.checked = Infinity;
  let hellos = 0;
  let updates = [];
  globalThis.fetch = async (url) => {
    if (!url.includes('/browser?')) { hellos++; return new Response(null, { status: 201 }); }
    return Response.json(updates.splice(0).map((data) => ({ seq: ++link.cursor, data })));
  };
  const receive = async (...arriving) => {
    updates = arriving;
    channel.stopped = false;
    channel.pause = async () => channel.stop();
    await channel.run();
  };
  await receive();
  const update = (n, id) => sealed(link, { type: 'sent', epoch: channel.epoch, n, id });
  const [first, second] = [await update(1, 'a'), await update(2, 'b')];
  await receive(first, first, second);
  await receive(second);
  assert.deepEqual([seen, hellos], [['a', 'b'], 1]);
  await receive(await update(2, 'c'));
  assert.deepEqual([seen, hellos], [['a', 'b'], 2]);
  await receive(await update(2, 'd'));
  assert.deepEqual([seen, hellos], [['a', 'b'], 3]);
});

test('an update that waited does not turn the phone’s clock back', async (t) => {
  mockClock(t, 1_000_000);
  globalThis.fetch = async () => new Response(null, { status: 201 });
  const channel = new PhoneChannel(await newLink(), {});
  const ahead = () => channel.now() - Date.now();
  await channel.hello();
  channel.hearTime(1_300_000);
  assert.equal(ahead(), 300_000);
  t.mock.timers.tick(60_000);
  channel.hearTime(1_310_000); // Written 50 seconds ago.
  assert.equal(ahead(), 300_000);
  // Here the phone's clock really was set back by five minutes.
  await channel.hello();
  t.mock.timers.tick(2_000);
  channel.hearTime(1_061_000);
  assert.equal(ahead(), 1_000);
});

test('a computer clock that is set back stops neither the channel nor the clean-up', async (t) => {
  const setClock = mockClock(t, 1_000_000_000);
  const reports = [];
  const pings = [];
  const link = await newLink();
  const channel = new PhoneChannel(link, { onUpdate: () => {}, onPhone: (reachable) => reports.push(reachable), onRemoved: () => {} });
  channel.checked = Infinity;
  let answers = true;
  let n = 0;
  globalThis.fetch = async (url) => {
    if (!url.includes('/browser?')) { pings.push(performance.now()); return new Response(null, { status: 201 }); }
    // The phone's clock doesn't change.
    return Response.json(answers ? [{ seq: ++n, data: await sealed(link, { type: 'pong', epoch: channel.epoch, n, now: performance.now() }) }] : []);
  };
  const run = async (ms) => {
    const end = performance.now() + ms;
    channel.stopped = false;
    channel.pause = async (pause) => { t.mock.timers.tick(pause); if (performance.now() >= end) channel.stop(); };
    await channel.run();
  };
  await run(5_000);
  setClock(-3_600_000);
  answers = false;
  pings.length = 0;
  await run(40_000);
  assert.ok(pings.length >= 3, 'it still asks the phone');
  assert.equal(reports.at(-1), false, 'and notices that it is gone');
  answers = true;
  await run(5_000);
  assert.equal(channel.now(), performance.now(), 'the phone’s time is known again');
});

test('a phone that never answers is reported soon, even if the server works', async (t) => {
  mockClock(t, 1_000_000);
  const reports = [];
  const channel = new PhoneChannel(await newLink(), { onUpdate: () => {}, onPhone: (reachable) => reports.push([Date.now() - 1_000_000, reachable]), onRemoved: () => {} });
  channel.checked = performance.now();
  globalThis.fetch = async (url) => (url.includes('/browser?') ? Response.json([]) : new Response(null, { status: 201 }));
  channel.pause = async () => {
    t.mock.timers.tick(1_000);
    if (Date.now() >= 1_020_000) channel.stop();
  };
  await channel.run();
  assert.deepEqual(reports[0], [11_000, false]);
});

test('unlinking says so when the link can’t be deleted', async (t) => {
  const transaction = { error: new Error('storage'), objectStore: () => ({ get: () => { queueMicrotask(() => transaction.onabort()); return {}; } }) };
  globalThis.indexedDB = { open: () => {
    const request = { result: { transaction: () => transaction, close: () => {} } };
    queueMicrotask(() => request.onsuccess());
    return request;
  } };
  t.after(() => { delete globalThis.indexedDB; });
  await assert.rejects(eraseLink(), /storage/);
});

/** As much of IndexedDB as the page uses. While `full` is set, nothing can be written. */
class Database {
  kept = new Map();
  full = false;

  transaction(_name, mode) {
    const now = new Map(this.kept);
    const copy = (value) => (ArrayBuffer.isView(value) ? value.slice() : value && { ...value });
    const requests = [];
    const request = (work) => { requests.push({ work }); return requests.at(-1); };
    const store = {
      get: (id) => request(() => copy(now.get(id))),
      put: (value, id) => request(() => { now.set(id, copy(value)); }),
      delete: (id) => request(() => { now.delete(id); }),
      clear: () => request(() => { now.clear(); }),
    };
    const transaction = { error: null, objectStore: () => store };
    queueMicrotask(() => {
      for (const one of requests) { one.result = one.work(); one.onsuccess?.(); }
      if (mode === 'readwrite' && this.full) { transaction.error = new Error('full'); return transaction.onabort(); }
      this.kept = now;
      transaction.oncomplete();
    });
    return transaction;
  }

  close() {}
}

async function newDatabase(t) {
  const database = new Database();
  globalThis.indexedDB = { open: () => {
    const request = { result: database };
    queueMicrotask(() => request.onsuccess());
    return request;
  } };
  t.after(() => { delete globalThis.indexedDB; });
  await saveLink(await newLink());
  return database;
}

test('unlinking only succeeds once the device key is gone, and goes on after a reload', async (t) => {
  const database = await newDatabase(t);
  const databases = new Set(['coppice-keyring', 'coppice-keyring-approvals']);
  let refuse = 'coppice-keyring';
  indexedDB.deleteDatabase = (name) => {
    const request = { error: new Error('refused') };
    queueMicrotask(() => { if (name === refuse) return request.onerror(); databases.delete(name); request.onsuccess(); });
    return request;
  };
  let files = true;
  const getDirectory = async () => ({ removeEntry: async () => {
    if (!files) throw new DOMException('none', 'NotFoundError');
    files = false;
  } });
  const before = Object.getOwnPropertyDescriptor(globalThis, 'navigator');
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { storage: { getDirectory } } });
  t.after(() => { delete globalThis.navigator; if (before) Object.defineProperty(globalThis, 'navigator', before); });

  await assert.rejects(eraseLink(), /refused/);
  assert.equal(await loadLink(), undefined, 'the link goes first');
  await assert.rejects(finishErasing(), /refused/);
  refuse = null;
  await finishErasing();
  assert.deepEqual([databases.size, files, database.kept.size], [0, false, 0]);

  databases.add('coppice-keyring');
  await saveLink(await newLink());
  await finishErasing();
  await eraseLink({ token: 'of the link before' });
  assert.ok(await loadLink(), 'a tab with an old link leaves the new one alone');
  assert.ok(databases.has('coppice-keyring'), 'the key of a new link stays');
});

/** The page as it opens. */
async function open() {
  const link = await loadLink();
  const outbox = new Outbox();
  return { link, outbox, keeper: new Keeper(outbox, { load: () => loadWaiting(link), save: (messages) => saveWaiting(link, messages) }) };
}

test('unsent messages that don’t open once are not replaced', async (t) => {
  await newDatabase(t);
  const first = await open();
  for (const id of ['1', '2', '3']) await first.keeper.add(id, 'a', id, 5);

  const second = await open();
  const decrypt = t.mock.method(crypto.subtle, 'decrypt', async () => { throw new Error('operation failed'); });
  await second.keeper.keep();
  await assert.rejects(second.keeper.add('4', 'a', '4', 6), UnreadableError);
  second.outbox.update([], ['a']);
  await second.keeper.keep();
  decrypt.mock.restore();
  await second.keeper.add('4', 'a', '4', 6);
  assert.deepEqual(second.outbox.of('a').map((m) => m.id), ['1', '2', '3', '4']);

  const third = await open();
  await third.keeper.keep();
  assert.deepEqual(third.outbox.of('a').map((m) => m.text), ['1', '2', '3', '4']);
});

test('a page with an old link leaves the messages of the new one alone', async (t) => {
  await newDatabase(t);
  const before = await open();
  await before.keeper.add('m', 'a', 'old', 5);
  await saveLink({ ...await newLink(), token: 'new' });
  const after = await open();
  await after.keeper.add('n', 'a', 'new', 6);
  await assert.rejects(before.keeper.add('o', 'a', 'late', 7), /unlinked/);
  before.outbox.update([], []);
  await before.keeper.keep();

  const reloaded = await open();
  await reloaded.keeper.keep();
  assert.deepEqual(reloaded.outbox.of('a').map((m) => m.text), ['new']);
});

test('a browser linked by an older version keeps what it says it saved', async (t) => {
  const database = await newDatabase(t);
  const first = await open();
  database.full = true;
  await first.keeper.keep();
  await assert.rejects(first.keeper.add('m', 'a', 'hi', 5), /full/);
  database.full = false;
  await first.keeper.add('m', 'a', 'hi', 5);

  const second = await open();
  await second.keeper.keep();
  assert.deepEqual(second.outbox.due(60_000), ['m']);
});

test('a quiet page asks less often, and at once when somebody uses it', async (t) => {
  mockClock(t, 1_000_000_000);
  let hidden = false;
  let polls = 0;
  const link = await newLink();
  const channel = new PhoneChannel(link, { onUpdate: () => {}, onPhone: () => {}, onRemoved: () => {}, hidden: () => hidden });
  channel.checked = Infinity;
  let answers = true;
  let n = 0;
  globalThis.fetch = async (url) => {
    if (!url.includes('/browser?')) return new Response(null, { status: 201 });
    polls++;
    return Response.json(answers ? [{ seq: polls, data: await sealed(link, { type: 'pong', epoch: channel.epoch, n: ++n }) }] : []);
  };
  const pollsIn = async (ms) => {
    polls = 0;
    channel.stopped = false;
    const end = Date.now() + ms;
    channel.pause = async (pause) => { t.mock.timers.tick(pause); if (Date.now() >= end) channel.stop(); };
    await channel.run();
    return polls;
  };
  assert.equal(await pollsIn(60_000), 60, 'it was just opened');
  assert.equal(await pollsIn(3_600_000), 1_200);
  hidden = true;
  assert.equal(await pollsIn(3_600_000), 360);
  answers = false;
  await pollsIn(60_000);
  assert.equal(await pollsIn(3_600_000), 120);
  hidden = false;
  assert.equal(await pollsIn(3_600_000), 720);

  channel.pause = PhoneChannel.prototype.pause;
  const waiting = channel.pause(60_000);
  channel.used();
  await waiting;
  assert.equal(channel.idle(), 1_000);
});

test('a Coppice worker that can’t start is ended', { skip: !existsSync(new URL('../vendor/coppice/connect.mjs', import.meta.url)) }, async (t) => {
  let ended = 0;
  globalThis.Worker = class {
    addEventListener(type, listener) { if (type === 'message') this.answer = listener; }
    postMessage({ id }) { queueMicrotask(() => this.answer({ data: { id, error: 'coppice_start_failed' } })); }
    terminate() { ended++; }
  };
  t.after(() => { delete globalThis.Worker; });
  globalThis.fetch = async () => Response.json({ devices: [] });
  await assert.rejects(wasRemoved({ ...await newLink(), device: 'd' }), /coppice_start_failed/);
  assert.equal(ended, 1);
});

test('the page imports everything it uses', async () => {
  const page = readFileSync(new URL('../app.js', import.meta.url), 'utf8');
  for (const file of ['arrange', 'channel', 'messages']) {
    const imported = page.match(new RegExp(`import \\{([^}]*)\\} from './${file}.js'`))[1].split(',').map((name) => name.trim());
    for (const name of Object.keys(await import(`../${file}.js`))) {
      if (new RegExp(`(?<![.\\w'])${name}\\(`).test(page)) assert.ok(imported.includes(name), name);
    }
  }
});

test('an answer that never ends is not kept', async () => {
  let sent = 0;
  const body = new ReadableStream({ pull(controller) { sent += 100_000; controller.enqueue(new Uint8Array(100_000)); } });
  await assert.rejects(readJson(new Response(body), 1_000_000), /too long/);
  assert.ok(sent < 2_000_000);
  assert.deepEqual(await readJson(new Response('[{"é":1}]')), [{ 'é': 1 }]);
});
