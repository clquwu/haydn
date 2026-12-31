import { execFileSync } from 'node:child_process';
import { createSign } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { APP, expect, serial, test, type Phone } from './support/phones';
import { createAccount, inviteLink, openChat, send, startOver, text } from './support/haydn';
import { address, localServers } from './support/local-servers';

test.describe.configure({ mode: 'serial' });

// Which two servers a chat is on, with four local servers of three operators: ours twice, Club that only passes requests on, and
// School that keeps chats together with us. Needs an app built with `haydn.listKeys`, and
// HAYDN_LIST_KEYS: a folder with made-up test keys, of which a.key and c.key sign here. Takes about 50 minutes, because a
// server has to be down for 10 to 20 minutes before chats go on without it.
// Not tested here: requests that one server passes on, and the shortest way. Both need https. See WhoIsAskedTest and ServerChoiceTest.
const keys = process.env.HAYDN_LIST_KEYS ?? '';
const OURS = 8797;
const OURS_TOO = 8798;
const CLUB = 8799;
const SCHOOL = 8800;
const all = [OURS, OURS_TOO, CLUB, SCHOOL];
const operators = new Map([[CLUB, 'Club'], [SCHOOL, 'School']]);
const jobs = new Map([[CLUB, 'passes_on'], [SCHOOL, 'keeps']]);
const MINUTE = 60_000;
const { start, stop, allow, ask, stopAll } = localServers('choice');
const others = (port: number) => all.filter((one) => one !== port);
const on = () => all.filter((port) => ask(port, 'SELECT COUNT(*) FROM mirrors') === '1');

let version = Math.floor(Date.now() / 1000);

/** The app opens with this list, as if it had just fetched it. */
async function useList(phone: Phone, ports: number[]) {
  await phone.terminateApp(APP);
  const list = Buffer.from(JSON.stringify({
    version, made_at_ms: Date.now(),
    servers: ports.map((port) => ({ address: address(port), operator: operators.get(port) ?? 'Haydn', identity: '0a'.repeat(32), known: !operators.has(port), job: jobs.get(port) })),
  }));
  const signatures = ['a', 'c'].map((name) =>
    createSign('sha256').update('haydn-list-release-v1\n').update(list).sign(readFileSync(join(keys, `${name}.key`)), 'base64'));
  const file = JSON.stringify({ list: list.toString('base64'), signatures }).replaceAll('"', '&quot;');
  const saved = `<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map><string name="list">${file}</string><long name="checked_at_ms" value="${Date.now()}" /></map>`;
  execFileSync('adb', ['-s', serial(phone), 'shell', `run-as ${APP} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/haydn_server_list.xml'`], { input: saved });
  await phone.launchApp(APP);
}

/** Now and then the tool can't read a busy phone's screen. That says nothing about the messages. */
const isThereOnce = (phone: Phone, message: string) =>
  expect.poll(() => text(phone, message).count().catch(() => -1), { timeout: 2 * MINUTE }).toBe(1);

/** The same while an app has just started. */
const openAgain = (phone: Phone, name: string) => openChat(phone, name).catch(() => openChat(phone, name));

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(async ({ phones: { alice, bob } }) => {
  test.skip(!keys, 'HAYDN_LIST_KEYS is not set');
  for (const port of all) await start(port, ...others(port));
  for (const phone of [alice, bob]) for (const port of all) allow(phone, port);
});
test.afterAll(stopAll);

/** Moves that aren't urgent wait for hours otherwise. */
const movesSoon = (phone: Phone, on: boolean) =>
  execFileSync('adb', ['-s', serial(phone), 'shell', `run-as ${APP} ${on ? 'touch' : 'rm -f'} files/moves-soon`]);
const keepsNothing = (port: number) => {
  for (const table of ['mirrors', 'handles']) expect(ask(port, `SELECT COUNT(*) FROM ${table}`), table).toBe('0');
};

test('with one other operator, a new chat is on both of our servers', async ({ phones: { alice, bob } }) => {
  test.setTimeout(6 * MINUTE);
  // Before the account exists, or the servers would count as entered by hand.
  for (const phone of [alice, bob]) await useList(phone, [OURS, OURS_TOO, CLUB]);
  // Before there is a chat: what is planned for one stays planned.
  movesSoon(alice, true);
  const servers = [OURS, OURS_TOO, CLUB].map(address).join(', ');
  await createAccount(alice, 'Alice', undefined, servers);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, servers);
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await send(bob, 'Hello');
  await expect(text(alice, 'Hello')).toBeVisible();
  await expect.poll(() => on().sort(), { timeout: 2 * MINUTE }).toEqual([OURS, OURS_TOO]);
  keepsNothing(CLUB);
});

test('it moves when somebody else keeps chats too, and loses nothing', async ({ phones: { alice, bob } }) => {
  test.setTimeout(12 * MINUTE);
  version += 1;
  await bob.terminateApp(APP);
  await send(alice, 'Before the move');
  await useList(alice, all);
  await openAgain(alice, 'Bob');
  await expect.poll(on, { timeout: 5 * MINUTE, intervals: [5_000] }).toContain(SCHOOL);
  await expect.poll(() => on().length, { timeout: 3 * MINUTE, intervals: [5_000] }).toBe(2);
  movesSoon(alice, false);
  await send(alice, 'After the move');
  await useList(bob, all);
  await openAgain(bob, 'Alice');
  for (const message of ['Before the move', 'After the move']) await isThereOnce(bob, message);
  await send(bob, 'Both are here');
  await expect(text(alice, 'Both are here')).toBeVisible({ timeout: MINUTE });
  keepsNothing(CLUB);
});

test('after a while a chat goes on without a server that is down, and loses nothing', async ({ phones: { alice, bob } }) => {
  test.setTimeout(50 * MINUTE);
  const [gone] = on().filter((port) => port !== SCHOOL);
  const next = gone === OURS ? OURS_TOO : OURS;
  await bob.terminateApp(APP);
  await stop(gone);
  await send(alice, 'Just went down');
  // A restart must not move anything.
  await new Promise((done) => setTimeout(done, 5 * MINUTE));
  expect(ask(next, 'SELECT COUNT(*) FROM mirrors')).toBe('0');
  await expect.poll(() => ask(next, 'SELECT COUNT(*) FROM mirrors'), { timeout: 20 * MINUTE, intervals: [10_000] }).toBe('1');
  await send(alice, 'Moved');
  // It comes back, passes on what it has, and closes the chat. Bob's phone still believes that the chat is there.
  await start(gone, ...others(gone));
  await expect.poll(() => ask(gone, 'SELECT COUNT(*) FROM closed_groups'), { timeout: 20 * MINUTE, intervals: [10_000] }).toBe('1');
  expect(on().sort()).toEqual([next, SCHOOL].sort());
  await bob.launchApp(APP);
  await openAgain(bob, 'Alice');
  for (const message of ['Just went down', 'Moved']) await isThereOnce(bob, message);
  await send(bob, 'Read all of it');
  await expect(text(alice, 'Read all of it')).toBeVisible({ timeout: MINUTE });
});

test('a chat leaves a server that is taken off the list', async ({ phones: { alice, bob } }) => {
  test.setTimeout(15 * MINUTE);
  await bob.terminateApp(APP);
  await send(alice, 'Waiting at the school');
  version += 1;
  await useList(alice, [OURS, OURS_TOO, CLUB]);
  await openChat(alice, 'Bob');
  await expect.poll(() => on().filter((port) => port !== SCHOOL).length, { timeout: 5 * MINUTE }).toBe(2);
  await send(alice, 'Without the school');
  await expect.poll(() => ask(SCHOOL, 'SELECT COUNT(*) FROM closed_groups'), { timeout: 8 * MINUTE, intervals: [10_000] }).toBe('1');
  await useList(bob, [OURS, OURS_TOO, CLUB]);
  await openAgain(bob, 'Alice');
  for (const message of ['Waiting at the school', 'Without the school']) await isThereOnce(bob, message);
  // Nothing depends on it any more.
  await stop(SCHOOL);
  await send(bob, 'The school is gone');
  await expect(text(alice, 'The school is gone')).toBeVisible({ timeout: MINUTE });
  await send(alice, 'And we go on');
  await expect(text(bob, 'And we go on')).toBeVisible({ timeout: MINUTE });
});
