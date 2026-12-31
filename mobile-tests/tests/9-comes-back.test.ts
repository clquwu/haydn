import { APP, expect, test, type Phone } from './support/phones';
import { createAccount, enterPin, fill, inviteLink, openChat, openTab, send, startOver, text } from './support/haydn';
import { address, localServers } from './support/local-servers';
import { backUp, emptyPhone, readWords, restoreFrom } from './support/restore';
import { listKeys, useList } from './support/server-list';

test.describe.configure({ mode: 'serial' });

// Accounts that weren't used for a year or longer, with servers of its own whose databases are changed as if the time had
// gone by. The servers tidy up every five minutes, so this takes about 30 minutes. Empties both phones. The last test
// needs an app built with `haydn.listKeys` and HAYDN_LIST_KEYS, see support/server-list.ts.
const ONE = 8797;
const TWO = 8798;
const THREE = 8799;
const FOUR = 8800;
const both = [ONE, TWO];
const { start, stop, allow, ask, stopAll } = localServers('comes-back');
const MINUTE = 60_000;
const tag = Date.now().toString(36).slice(-4);
const username = `back_${tag}`;
const hers = `hers_${tag}`;
let words = '';
let account = '';

const onBoth = (question: string, database?: string) => both.map((port) => ask(port, question, database)).join(' ');

/** As if nobody had used Bob's account for so long. One server after the other, because one that starts asks the other one. */
async function letMonthsGoBy(months: number) {
  for (const port of both) {
    await stop(port);
    ask(port, `UPDATE account_use SET month = month - ${months} WHERE account_id = '${account}'`);
    await start(port, ...both.filter((one) => one !== port));
  }
}

const isAsleep = () => expect.poll(() => onBoth(`SELECT state FROM account_use WHERE account_id = '${account}'`), { timeout: 7 * MINUTE, intervals: [5_000] }).toBe('2 2');
const names = () => onBoth(`SELECT handle FROM handles WHERE account_id = '${account}'`);
const backups = () => onBoth(`SELECT COUNT(*) > 0 FROM backup_chunks WHERE owner_account = '${account}'`, 'haydn_relay_backups.sqlite');

async function openUsername(phone: Phone) {
  await openTab(phone, 'You');
  if (!(await text(phone, /^(Publish|Update) username$/).isVisible())) await text(phone, 'Username').first().tap();
  await expect(phone.screen.getByRole('textfield').last()).toBeVisible();
}

async function publish(phone: Phone, name: string, result: string | RegExp) {
  await openUsername(phone);
  await fill(phone.screen.getByRole('textfield').last(), name);
  await phone.screen.keyboard.hide();
  await text(phone, /^(Publish|Update) username$/).tap();
  await expect(text(phone, result).first()).toBeVisible({ timeout: MINUTE });
}

/** From an invite of Alice's phone to messages in both directions. */
async function meetAgain(alice: Phone, bob: Phone, hello: string) {
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await text(bob, /^Send (private )?request$/).tap();
  await text(alice, 'Requests (1)').tap({ timeout: MINUTE });
  await text(alice, 'Accept').tap();
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: MINUTE });
  await send(alice, `${hello} from Alice`);
  await openTab(bob, 'Chats');
  await text(bob, new RegExp(`${hello} from Alice`)).first().tap({ timeout: MINUTE });
  await send(bob, `${hello} from Bob`);
  await expect(text(alice, `${hello} from Bob`)).toBeVisible({ timeout: MINUTE });
}

/** Two new accounts with a chat. */
async function begin(alice: Phone, bob: Phone, servers: string) {
  await createAccount(alice, 'Alice', undefined, servers);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, servers);
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await send(bob, 'A long time ago');
  await expect(text(alice, 'A long time ago')).toBeVisible();
  await openTab(bob, 'Chats');
}

/** Bob's username tells which account is his. */
async function nameBob(bob: Phone, name: string) {
  await publish(bob, name, `Active: @${name}`);
  await expect.poll(() => onBoth(`SELECT COUNT(*) FROM handles WHERE handle = '${name}'`), { timeout: MINUTE }).toBe('1 1');
  account = ask(ONE, `SELECT account_id FROM handles WHERE handle = '${name}'`);
  expect(account).toMatch(/^[0-9a-f]{64}$/);
}

/** Alice can't have Bob's username, and keeps the one that she has, on every server. */
async function isRefused(alice: Phone) {
  await publish(alice, username, /is taken/);
  // Long enough for the app to look after everything about usernames again.
  await new Promise((done) => setTimeout(done, 15_000));
  expect(onBoth(`SELECT COUNT(*) FROM handles WHERE handle = '${hers}'`)).toBe('1 1');
  await expect(text(alice, `Active: @${hers}`).first()).toBeVisible();
}

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(async ({ phones: { alice, bob } }) => {
  await start(ONE, TWO);
  await start(TWO, ONE);
  for (const phone of [alice, bob]) for (const port of both) allow(phone, port);
});
test.afterAll(stopAll);

test('after a year without use, the words bring the account and its username back', async ({ phones: { alice, bob } }) => {
  test.setTimeout(20 * MINUTE);
  const servers = both.map(address).join(', ');
  await begin(alice, bob, servers);
  await nameBob(bob, username);
  await publish(alice, hers, `Active: @${hers}`);
  words = await readWords(bob);
  await openTab(bob, 'Chats');
  await expect.poll(backups, { timeout: 2 * MINUTE }).toBe('1 1');
  emptyPhone(bob);

  await letMonthsGoBy(13);
  await isAsleep();
  // Everything is gone but the list of his phones and his name.
  expect(names().trim()).toBe('');
  expect(backups()).toBe('0 0');
  expect(onBoth(`SELECT COUNT(*) FROM kept_names WHERE handle = '${username}' AND account_id = '${account}'`)).toBe('1 1');
  await isRefused(alice);

  await restoreFrom(bob, 'Bob', words, servers);
  await expect.poll(() => onBoth(`SELECT state FROM account_use WHERE account_id = '${account}'`), { timeout: 2 * MINUTE }).toBe('1 1');
  await publish(bob, username, `Active: @${username}`);
  await expect.poll(names, { timeout: MINUTE }).toBe(`${username} ${username}`);
  await isRefused(alice);
  await meetAgain(alice, bob, `Back ${tag}`);
});

test('a phone that was off for a year goes on, and puts back what the servers dropped', async ({ phones: { alice, bob } }) => {
  test.setTimeout(20 * MINUTE);
  await backUp(bob);
  await expect.poll(backups, { timeout: MINUTE }).toBe('1 1');
  await bob.terminateApp(APP);
  await letMonthsGoBy(13);
  await isAsleep();
  expect(backups()).toBe('0 0');
  await openTab(alice, 'Chats');
  await text(alice, new RegExp(`Back ${tag} from Bob`)).first().tap();
  await send(alice, `Are you there ${tag}`);

  await bob.launchApp(APP);
  await openTab(bob, 'Chats');
  await text(bob, new RegExp(`Are you there ${tag}`)).first().tap({ timeout: 2 * MINUTE });
  await send(bob, `Only my phone was off ${tag}`);
  await expect(text(alice, `Only my phone was off ${tag}`)).toBeVisible({ timeout: 2 * MINUTE });
  await openTab(bob, 'Chats');
  await expect.poll(names, { timeout: 5 * MINUTE, intervals: [5_000] }).toBe(`${username} ${username}`);
  // The phone's clock didn't move with the servers. After a real year its daily backup would be due.
  await backUp(bob);
  await expect.poll(backups, { timeout: 2 * MINUTE, intervals: [5_000] }).toBe('1 1');
});

/** The app with the list, before setup. Returns the servers that it begins with, which have to stay as they are. */
async function listed(phone: Phone, ports: number[]) {
  await useList(phone, Math.floor(Date.now() / 1000), ports.map((port) => ({ address: address(port), operator: `Haydn ${port}`, known: true })));
  await phone.screen.getByLabel('Network settings').tap();
  await expect(text(phone, 'Server addresses (comma-separated)')).toBeVisible();
  const servers = (await phone.screen.getByRole('textfield').first().getText()).trim();
  await text(phone, 'Done').tap();
  return servers;
}

test('after more than three years the app says that the account is gone, and a new one can begin', async ({ phones: { alice, bob } }) => {
  test.skip(!listKeys, 'HAYDN_LIST_KEYS is not set');
  test.setTimeout(25 * MINUTE);
  emptyPhone(bob);
  // A year until it falls asleep, and two more until everything goes.
  await letMonthsGoBy(40);
  await expect.poll(() => onBoth(`SELECT COUNT(*) FROM account_statements WHERE account_id = '${account}'`), { timeout: 7 * MINUTE, intervals: [5_000] }).toBe('0 0');
  expect(onBoth(`SELECT COUNT(*) FROM kept_names WHERE account_id = '${account}'`)).toBe('0 0');

  // An app begins with three servers of its list, and asks the others only when these three don't know the account.
  const all = [...both, THREE, FOUR];
  const others = (port: number) => all.filter((one) => one !== port);
  for (const port of [THREE, FOUR]) {
    await start(port, ...others(port));
    for (const phone of [alice, bob]) allow(phone, port);
  }
  const shown = await listed(bob, all);
  const first = all.filter((port) => shown.includes(address(port)));
  expect(first).toHaveLength(3);
  const [other] = all.filter((port) => !first.includes(port));
  const forgotten = /^Haydn’s servers don’t know this account\. .* go back and make a new account\.$/;
  const again = async (says: RegExp) => {
    await text(bob, 'Restore Haydn account').scrollIntoViewIfNeeded();
    await text(bob, 'Restore Haydn account').tap();
    await enterPin(bob, () => text(bob, says).isVisible());
  };

  // Nothing is known as long as one server is missing, whichever it is.
  const silent = /^Some servers didn’t answer, and the others don’t know this account\./;
  await stop(other);
  await restoreFrom(bob, 'Bob', words, shown, false, true, { open: false, until: silent });
  await expect(text(bob, forgotten)).not.toBeVisible();
  await start(other, ...others(other));
  await again(forgotten);
  await stop(first[0]);
  await again(silent);
  await expect(text(bob, forgotten)).not.toBeVisible();
  await start(first[0], ...others(first[0]));
  await again(forgotten);
  await expect(text(bob, /^Start again/)).not.toBeVisible();
  expect(onBoth(`SELECT COUNT(*) FROM account_statements WHERE account_id = '${account}'`)).toBe('0 0');

  for (let i = 0; i < 2; i++) await bob.screen.getByLabel('Back').first().tap();
  await createAccount(bob, 'Bob', undefined, shown);
  await expect(text(bob, 'No chats yet')).toBeVisible();
  // Alice still has the chat with his old account.
  await meetAgain(alice, bob, `From the start ${tag}`);
});

test('an account that is only on another listed server comes back while one of the first ones is off', async ({ phones: { bob } }) => {
  test.skip(!listKeys, 'HAYDN_LIST_KEYS is not set');
  test.setTimeout(10 * MINUTE);
  const all = [...both, THREE, FOUR];
  emptyPhone(bob);
  const shown = await listed(bob, all);
  const [other] = all.filter((port) => !shown.includes(address(port)));
  const [off] = all.filter((port) => port !== other);
  await createAccount(bob, `Only ${tag}`, undefined, address(other));
  words = await readWords(bob);
  await new Promise((done) => setTimeout(done, 15_000));
  // Only somebody who restored an account has a second list of phones. The accounts for single chats never have one.
  const restored = () => Number(ask(other, 'SELECT COUNT(*) FROM account_statements WHERE revision = 2'));
  const before = restored();
  emptyPhone(bob);
  // The list has the same order each time, so the app begins with the same three.
  expect(await listed(bob, all)).toBe(shown);
  await stop(off);
  try {
    await restoreFrom(bob, `Only ${tag}`, words, shown, false, true, { open: false });
    await expect(text(bob, /^Some servers didn’t answer|^Couldn’t verify/)).not.toBeVisible();
    await expect.poll(restored, { timeout: MINUTE }).toBe(before + 1);
  } finally {
    await start(off, ...all.filter((port) => port !== off));
  }
});
