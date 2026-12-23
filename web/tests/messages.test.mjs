import assert from 'node:assert/strict';
import { test } from 'node:test';
import { arrange } from '../arrange.js';
import { Keeper, Outbox, dropExpired, tooLong } from '../messages.js';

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
  outbox.update([chat('b', 'other')], ['a', 'b']);
  assert.equal(outbox.of('a').length, 1);
  outbox.update([chat('a', 'newer')], ['a', 'b']);
  assert.equal(outbox.of('a').length, 0);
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
  assert.deepEqual(outbox.due(60_000), ['m', 'n']);
  assert.deepEqual(store.kept.map((m) => m.id), ['m', 'n']);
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
