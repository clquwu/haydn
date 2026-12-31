import { execFileSync } from 'node:child_process';
import { appendFileSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { expect, test } from './support/phones';
import { createAccount, inviteLink, openChat, send, servers, startOver, text } from './support/haydn';

/*
 * Phones ask one server through another one. Club, which keeps no chats, usually does that. Needs `set.sh https`: over http, and with
 * one server only, phones ask it themselves. Empties both phones.
 */
test.skip(!process.env.HAYDN_LOCAL_HTTPS, 'needs `set.sh https`');
test.describe.configure({ mode: 'serial' });
const run = join(__dirname, '../.run');
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const sql = (command: string) => execFileSync('sqlite3', [join(run, 'relay-data/haydn_relay_meta.sqlite'), command], { encoding: 'utf8' }).trim();
type Asked = { at: number; port: number; by?: string; path?: string };
const askedByPhones = (since: number) => readFileSync(join(run, 'asked.log'), 'utf8').split('\n').filter(Boolean)
  .map((line) => JSON.parse(line) as Asked).filter((one) => one.at >= since && one.by === 'phone' && one.path);
/** For asked.py: from here on, only our own two are left to pass on for each other. */
const note = (clubIsOff: boolean) => appendFileSync(join(run, 'asked.log'), `${JSON.stringify({ at: Date.now(), clubIsOff })}\n`);
let key = '';

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.afterAll(() => {
  if (key) { servers('stop', 'relay'); sql(`UPDATE node_identity SET private_key = x'${key}'`); }
  servers('servers');
});

test('a chat goes through the server in between', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await createAccount(alice, 'Alice');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' });
  await text(alice, 'Requests (1)').tap({ timeout: 45_000 });
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await send(bob, 'Through another server');
  await expect(text(alice, 'Through another server')).toHaveCount(1, { timeout: 60_000 });
  await send(alice, 'And back');
  await expect(text(bob, 'And back')).toHaveCount(1, { timeout: 60_000 });
  // On both servers before one of them is changed below.
  await wait(20);
});

test('without the one in between, the chat goes on, and still no phone asks a server itself', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const began = Date.now();
  note(true);
  servers('stop', 'relay3');
  try {
    await send(alice, 'Club is off');
    await expect(text(bob, 'Club is off')).toHaveCount(1, { timeout: 90_000 });
    await send(bob, 'I still get it');
    await expect(text(alice, 'I still get it')).toHaveCount(1, { timeout: 60_000 });
    await wait(30);
    const asked = askedByPhones(began);
    const passedOn = asked.filter((one) => one.path!.startsWith('/v1/forward'));
    console.log(`Without Club: ${asked.length} requests, ${passedOn.length} of them passed on`);
    expect(passedOn.length).toBeGreaterThan(0);
    expect(asked.filter((one) => [8787, 8791].includes(one.port) && !one.path!.startsWith('/v1/forward') && one.path !== '/v1/sealed/key')).toEqual([]);
  } finally {
    servers('servers');
    note(false);
  }
});

test('a server that comes back with a different key gets nothing', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await wait(20);
  servers('stop', 'relay');
  key = sql('SELECT hex(private_key) FROM node_identity');
  sql(`UPDATE node_identity SET private_key = x'${'42'.repeat(32)}'`);
  servers('servers');
  // Or the chat goes on there.
  servers('pause', 'relay2');
  await send(alice, 'Not for an impostor');
  await wait(25);
  await expect(text(bob, 'Not for an impostor')).toHaveCount(0);
  servers('stop', 'relay');
  sql(`UPDATE node_identity SET private_key = x'${key}'`);
  key = '';
  servers('servers');
  await expect(text(bob, 'Not for an impostor')).toHaveCount(1, { timeout: 120_000 });
});
