import assert from 'node:assert/strict';
import { test } from 'node:test';
import { arrange } from '../arrange.js';
import { Keeper, Outbox, Problems, Sender, dropExpired, tooLong, watch } from '../messages.js';

const chat = (id, ...messages) => ({ id, messages: messages.map((m) => (typeof m === 'string' ? { id: m } : m)) });

test('a message is sent again until the phone answers, even if it never shows up in the chat', () => {
  const outbox = new Outbox();
  outbox.add('m', 'a', 'hi', 0);
  assert.deepEqual(outbox.due(10_000), ['m']);
  outbox.get('m').tried = 10_000;
  assert.deepEqual(outbox.due(12_000), []);
  assert.deepEqual(outbox.due(20_000), ['m']);
  outbox.answered('m', true);
  assert.deepEqual(outbox.due(60_000), []);
  assert.deepEqual(outbox.toSave(), []);
  assert.equal(outbox.of('a')[0].state, 'sent', 'shown until the phone’s copy is there');
  assert.equal(outbox.of('a')[0].status, 'Sending', 'the phone may still be offline');
  outbox.update([chat('b', 'other')], ['a', 'b']);
  assert.equal(outbox.of('a').length, 1);
  outbox.update([chat('a', 'newer')], ['a', 'b']);
  assert.equal(outbox.of('a').length, 0);
});

test('a problem is only shown in the chat it belongs to', () => {
  let shown = '';
  const problems = new Problems((text) => { shown = text; });
  problems.open('a');
  problems.say('a', 'not saved');
  assert.equal(shown, 'not saved');
  problems.open('b');
  problems.say('a', 'not deleted');
  assert.equal(shown, '');
  problems.open('a');
  assert.equal(shown, 'not deleted');
  problems.open(null);
  problems.open('a');
  assert.equal(shown, '', 'said once');
});

test('a refused message waits for the person', () => {
  const outbox = new Outbox();
  outbox.add('m', 'a', 'hi', 0);
  outbox.answered('m', false);
  assert.deepEqual(outbox.due(60_000), []);
  outbox.update([chat('a', 'newer')], ['a']);
  assert.equal(outbox.of('a')[0].state, 'failed');
  outbox.retry('m');
  assert.deepEqual(outbox.due(60_000), ['m']);
});

test('unconfirmed messages survive a reload with their ID, and go when their chat goes', () => {
  const before = new Outbox();
  before.add('m', 'a', 'hi', 5);
  before.add('n', 'b', 'secret', 6);
  const after = new Outbox();
  after.restore(JSON.parse(JSON.stringify(before.toSave())));
  assert.deepEqual(after.due(60_000), ['m', 'n']);
  after.update([], ['a']);
  assert.deepEqual(after.toSave(), [{ id: 'm', chat: 'a', text: 'hi', at: 5, state: 'waiting' }]);
  after.update([chat('a', 'm')], ['a']);
  assert.deepEqual(after.toSave(), []);
});

test('a message for a chat that is locked on the phone waits until it is unlocked', () => {
  const before = new Outbox();
  before.add('m', 'a', 'hi', 5);
  before.update([], ['b'], ['a']);
  assert.deepEqual(before.due(60_000), []);
  const after = new Outbox();
  after.restore(before.toSave());
  after.update([], ['b'], ['a']);
  assert.deepEqual(after.due(60_000), []);
  after.update([chat('a')], ['a', 'b'], []);
  assert.deepEqual(after.due(60_000), ['m']);
  after.update([], ['b'], []);
  assert.deepEqual(after.toSave(), [], 'deleted on the phone');
});

/** What one browser keeps over several openings of the page. */
class Store {
  kept = [];
  load = async () => structuredClone(this.kept);
  save = async (messages) => { this.kept = structuredClone(messages); };
}

test('a message the phone has taken does not come back with a reload', async () => {
  const store = new Store();
  store.kept = [{ id: 'm', chat: 'a', text: 'hi', at: 5, state: 'waiting' }];
  const outbox = new Outbox();
  const keeper = new Keeper(outbox, store);
  await keeper.keep();
  outbox.update([chat('a', 'm')], ['a']);
  await keeper.keep();
  assert.deepEqual(store.kept, []);
});

test('a message written before the old ones are read does not replace them', async () => {
  const store = new Store();
  store.kept = [{ id: 'm', chat: 'a', text: 'hi', at: 5, state: 'waiting' }];
  const outbox = new Outbox();
  const keeper = new Keeper(outbox, store);
  await keeper.add('n', 'a', 'quick', 6);
  assert.deepEqual(store.kept.map((m) => m.id).sort(), ['m', 'n']);
});

test('a message is only deleted once the store has done it, and nothing is compared without a change', async () => {
  const store = new Store();
  store.kept = [{ id: 'm', chat: 'a', text: 'hi', at: 5, state: 'failed' }];
  const outbox = new Outbox();
  const keeper = new Keeper(outbox, store);
  await keeper.keep();
  const { save } = store;
  store.save = async () => { throw new Error('storage'); };
  await assert.rejects(keeper.remove('m'), /storage/);
  assert.equal(outbox.of('a').length, 1);
  store.save = save;
  // Somebody chose to send it again before the store was asked.
  outbox.retry('m');
  await keeper.remove('m');
  assert.equal(outbox.of('a').length, 1);
  outbox.answered('m', false);
  await keeper.remove('m');
  assert.deepEqual([store.kept, outbox.of('a')], [[], []]);

  await keeper.keep();
  outbox.toSave = () => { throw new Error('looked again'); };
  await keeper.keep();
  delete outbox.toSave;
  outbox.add('n', 'a', 'quick', 6);
  store.save = async () => { throw new Error('storage'); };
  await keeper.keep();
  store.save = save;
  await keeper.keep();
  assert.deepEqual(store.kept.map((m) => m.id), ['n']);
});

test('a failed message only goes out again once that is saved', async () => {
  const store = new Store();
  store.kept = [{ id: 'm', chat: 'a', text: 'hi', at: 5, state: 'failed' }];
  const outbox = new Outbox();
  const keeper = new Keeper(outbox, store);
  await keeper.keep();
  const { save } = store;
  store.save = async () => { throw new Error('storage'); };
  await assert.rejects(keeper.retry('m'), /storage/);
  assert.deepEqual(outbox.due(60_000), []);
  store.save = save;
  await keeper.retry('m');
  assert.equal(store.kept[0].state, 'waiting');
  assert.deepEqual(outbox.due(60_000), ['m']);
});

test('the page is told when messages come back that could not be read at first', async () => {
  const store = new Store();
  store.kept = [{ id: 'm', chat: 'a', text: 'hi', at: 5, state: 'failed' }];
  const { load } = store;
  const outbox = new Outbox();
  const shown = [];
  const keeper = new Keeper(outbox, store, () => shown.push(outbox.of('a').map((m) => m.status)));
  store.load = async () => { throw new Error('storage'); };
  await keeper.keep();
  assert.deepEqual(shown, []);
  store.load = load;
  await keeper.keep();
  await keeper.keep();
  assert.deepEqual(shown, [['Not sent']]);
});

test('a message is only taken once it is saved, and saved ones survive a store that fails', async () => {
  const store = new Store();
  store.kept = [{ id: 'm', chat: 'a', text: 'hi', at: 5, state: 'waiting' }];
  const { load, save } = store;
  const outbox = new Outbox();
  const keeper = new Keeper(outbox, store);
  const broken = async () => { throw new Error('storage'); };

  store.load = broken;
  await keeper.keep();
  await assert.rejects(keeper.add('n', 'a', 'new', 6));
  assert.deepEqual(store.kept.map((m) => m.id), ['m'], 'what could not be read is not replaced');
  Object.assign(store, { load, save: broken });
  await assert.rejects(keeper.add('n', 'a', 'new', 6));
  assert.deepEqual(outbox.due(60_000), ['m'], 'the old one is back, and the new one does not go out');

  let written;
  store.save = async (messages) => { await new Promise((resolve) => { written = resolve; }); await save(messages); };
  const adding = keeper.add('n', 'a', 'new', 6);
  await new Promise(setImmediate);
  assert.equal(outbox.get('n'), undefined, 'not before it is written');
  written();
  await adding;
  assert.deepEqual(outbox.of('a').map((m) => m.id), ['m', 'n']);
  assert.deepEqual(store.kept.map((m) => m.id), ['m', 'n']);
});

/** An outbox whose requests end when the test says so. */
function sending(t) {
  let now = 1_000;
  t.mock.method(performance, 'now', () => now);
  const outbox = new Outbox();
  const open = new Map();
  const asked = [];
  const post = ({ id }) => new Promise((resolve, reject) => {
    assert.ok(!open.has(id), 'the last request for it is still open');
    asked.push(id);
    open.set(id, (error) => { open.delete(id); if (error) reject(error); else resolve(); });
  });
  const sender = new Sender(outbox, post, () => {});
  const end = async (id, error) => { open.get(id)(error); await new Promise(setImmediate); };
  const later = (ms) => { now += ms; sender.run(); };
  return { outbox, sender, asked, end, later };
}

test('a chat’s messages go out in the order they were written, also after a reload and after a failure', async (t) => {
  const { outbox, sender, asked, end, later } = sending(t);
  outbox.restore(['a1', 'a2', 'a3'].map((id) => ({ id, chat: 'a', text: id, at: 1, state: 'waiting' })));
  outbox.add('b1', 'b', 'hi', 2);
  sender.run();
  assert.deepEqual(asked, ['a1', 'b1'], 'other chats don’t wait');
  await end('a1', new Error('unavailable'));
  assert.deepEqual(asked, ['a1', 'b1'], 'the next one doesn’t overtake it, and it is not tried again at once');
  later(9_000);
  await end('a1');
  await end('a2', Object.assign(new Error('refused'), { refused: true }));
  assert.deepEqual(asked, ['a1', 'b1', 'a1', 'a2', 'a3']);
  assert.equal(outbox.get('a2').state, 'failed');
});

test('a request that takes long is not made a second time next to it', async (t) => {
  const { outbox, sender, asked, end, later } = sending(t);
  outbox.add('m', 'a', 'hi', 0);
  sender.run();
  for (let i = 0; i < 19; i++) later(1_000);
  assert.deepEqual(asked, ['m']);
  await end('m');
  later(7_000);
  assert.deepEqual(asked, ['m'], 'the phone has time to answer');
  later(2_000);
  assert.deepEqual(asked, ['m', 'm']);
});

test('messages that the phone can’t send are refused before they are sent', () => {
  assert.equal(tooLong('x'.repeat(28 * 1024), false), false);
  assert.equal(tooLong('x'.repeat(28 * 1024 + 1), false), true);
  assert.equal(tooLong('é'.repeat(15_000), false), true);
  assert.equal(tooLong('x'.repeat(7_600), true), false);
  assert.equal(tooLong('x'.repeat(8_000), true), true);
});

test('expired messages go at the phone’s time, and quiet chats are left alone', () => {
  const quiet = chat('a', 'm');
  const timed = chat('b', { id: 'x', expires: 100 }, { id: 'y', expires: 200 }, 'z');
  const untouched = quiet.messages;
  assert.equal(dropExpired([quiet, timed], 99), 100);
  assert.equal(timed.messages.length, 3);
  assert.equal(dropExpired([quiet, timed], 100), 200);
  assert.deepEqual(timed.messages.map((m) => m.id), ['y', 'z']);
  assert.equal(quiet.messages, untouched);
  assert.equal(dropExpired([quiet, timed], 200), Infinity);
});

test('a quote goes when the quoted message expires', () => {
  const answered = chat('a', { id: 'x', quote: 'secret', quote_expires: 100 });
  assert.equal(dropExpired([answered], 99), 100);
  assert.equal(answered.messages[0].quote, 'secret');
  assert.equal(dropExpired([answered], 100), Infinity);
  assert.equal(answered.messages[0].quote, undefined);
});

test('the open chat is only drawn again when something in it changed', () => {
  const outbox = new Outbox();
  const chats = new Map([['open', chat('open', { id: 'x', quote: 'secret', quote_expires: 100 }, { id: 'y', expires: 200 })], ['other', chat('other')]]);
  const changed = watch();
  const draws = () => changed(chats.get('open'), chats.get('open').messages, outbox.version);
  assert.equal(draws(), true);
  for (let i = 0; i < 1_000; i++) {
    const news = chat('other', `m${i}`);
    chats.set('other', news);
    outbox.update([news], ['open', 'other']);
    dropExpired(chats.values(), 50);
    assert.equal(draws(), false);
  }
  for (const now of [100, 200]) {
    dropExpired(chats.values(), now);
    assert.equal(draws(), true, 'something expired');
    assert.equal(draws(), false);
  }
  outbox.add('m', 'open', 'hi', 0);
  assert.equal(draws(), true);
  outbox.answered('m', true);
  assert.equal(draws(), true);
  chats.set('open', chat('open', 'm'));
  outbox.update([chats.get('open')], ['open', 'other']);
  assert.equal(draws(), true);
});

/** As much of a list element as `arrange` uses. */
class List {
  children = [];
  moves = 0;
  get firstElementChild() { return this.children[0] ?? null; }
  insertBefore(node, next) {
    this.moves++;
    this.drop(node);
    this.children.splice(next ? this.children.indexOf(next) : this.children.length, 0, node);
    node.list = this;
  }
  drop(node) { this.children = this.children.filter((child) => child !== node); }
}
const node = (name) => ({
  name,
  remove() { this.list.drop(this); },
  get nextElementSibling() { return this.list.children[this.list.children.indexOf(this) + 1] ?? null; },
});

test('only the rows that changed place are touched', () => {
  const list = new List();
  const [a, b, c, d] = ['a', 'b', 'c', 'd'].map(node);
  arrange(list, [a, b, c]);
  list.moves = 0;
  arrange(list, [a, b, c]);
  assert.equal(list.moves, 0);
  arrange(list, [c, a, b]);
  assert.equal(list.moves, 1, 'a chat with a new message moves up, the others stay');
  arrange(list, [d, c, b]);
  assert.deepEqual(list.children.map((n) => n.name), ['d', 'c', 'b']);
  assert.equal(list.moves, 2);
  arrange(list, []);
  assert.equal(list.children.length, 0);
});
