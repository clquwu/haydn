import { execFileSync } from 'node:child_process';
import { existsSync, rmSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { moveClocks, restoreClocks } from './support/clock';
import { expect, test, type Phone } from './support/phones';
import { adb, createAccount, field, fill, openTab, settingsRow, startOver, text } from './support/haydn';

test.describe.configure({ mode: 'serial' });

/*
 * A server that says nothing about usernames for ten minutes, or refuses everything about them, and then works again. The app
 * must not ask it all the time, and a changed username and somebody who was unblocked must reach it afterwards, without the user.
 * Needs relays built with the feature `lying-relay` that know `hold` and `fail`: HAYDN_HOLDS=yes. Empties both phones.
 */
const MINUTE = 60_000;
const TEN = Number(process.env.HAYDN_SILENT_MINUTES ?? 10);
/** The app tries more often for so long after the user asked for something. */
const URGENT = 15;
const run = join(__dirname, '../.run');
/** Both are Alice's own. Only the first one fails: without any answer the app wouldn't take a new username at all. */
const SERVERS = ['relay-data', 'relay2-data'];
const tag = Date.now().toString(36).slice(-5);
const wait = (ms: number) => new Promise((done) => setTimeout(done, ms));

/** What the first server does from now on. */
const say = (rule: string) => {
  const file = join(run, SERVERS[0], 'lies');
  if (rule) writeFileSync(file, `${rule}\n`);
  else if (existsSync(file)) rmSync(file);
};
/** What each of the two servers has: the usernames, and how many people it declines requests from. */
const onServers = () => SERVERS.map((server) => execFileSync('sqlite3', ['-readonly', join(run, server, 'haydn_relay_meta.sqlite'),
  "SELECT (SELECT COALESCE(group_concat(handle), '') FROM handles) || ' ' || (SELECT COUNT(*) FROM blocked_senders)"], { encoding: 'utf8' }).trim());
const both = (what: string) => SERVERS.map(() => what);
/** How often the phone asked for this so far, of the server that it asked more often: the one that fails. No IDs in these lines. */
const asked = (phone: Phone, what: RegExp) => {
  const lines = adb(phone, 'logcat', '-d', '-s', 'HaydnWho:*').split('\n').filter((line) => what.test(line));
  return Math.max(...[0, 1].map((n) => lines.filter((line) => line.includes(` at own server ${n}`)).length));
};
const USERNAMES = /\/v1\/handles/;
const UNBLOCK = /DELETE \/v1\/handles\/blocks\//;

async function setUsername(phone: Phone, name: string) {
  await openTab(phone, 'You');
  const button = text(phone, /^(Publish|Update) username$/);
  if (!(await button.isVisible())) await text(phone, 'Username').first().tap();
  await fill(phone.screen.getByRole('textfield').last(), name);
  await phone.screen.keyboard.hide();
  await button.tap();
}

async function askByUsername(phone: Phone, name: string) {
  await openTab(phone, 'Chats');
  await phone.screen.getByLabel('New chat').tap();
  await text(phone, 'Join').first().tap();
  await fill(field(phone), `@${name}`);
  await phone.screen.keyboard.hide();
  await text(phone, `Send request to @${name}`).tap();
  await expect(phone.screen.getByLabel('New chat')).toBeVisible();
}

async function block(alice: Phone, bob: Phone, name: string) {
  await openTab(alice, 'Chats');
  await askByUsername(bob, name);
  await text(alice, '1 contact request').tap({ timeout: MINUTE });
  await text(alice, 'Block').tap();
  await expect(text(alice, 'Block')).not.toBeVisible();
}

async function unblock(alice: Phone) {
  await (await settingsRow(alice, 'Blocked people')).tap();
  await alice.screen.getByLabel('Unblock Bob').tap();
  await expect(alice.screen.getByLabel('Unblock Bob')).not.toBeVisible();
  await alice.screen.getByLabel('Close Blocked people').tap();
}

/** Counts for ten minutes. How often it asked in each of them goes into the result. */
async function count(alice: Phone, began: { all: number; unblocks: number }, name: string) {
  const each: number[] = [];
  let last = began.all;
  for (let minute = 1; minute <= TEN; minute++) {
    await wait(MINUTE);
    const now = asked(alice, USERNAMES);
    each.push(now - last);
    last = now;
  }
  const looks = asked(alice, UNBLOCK) - began.unblocks;
  console.log(`SILENT ${name}: ${last - began.all} questions about usernames in ${TEN} minutes, each minute ${each.join(' ')}; asked ${looks} times to unblock`);
  return looks;
}

/** From when the server works again until both have the new username and decline nobody any more. */
async function arrives(name: string, minutes: number) {
  const began = Date.now();
  await expect.poll(onServers, { timeout: minutes * MINUTE, intervals: [1_000] }).toEqual(both(`${name} 0`));
  console.log(`ARRIVED after ${Math.round((Date.now() - began) / 1_000)} s`);
}

test.skip(process.env.HAYDN_HOLDS !== 'yes', 'needs servers that hold back answers');
test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(({ phones: { alice } }) => { adb(alice, 'logcat', '-G', '16M'); });
test.afterAll(({ phones: { alice } }) => { say(''); restoreClocks([alice]); });

test('a server that refuses for ten minutes gets the username and the unblocking soon afterwards', async ({ phones: { alice, bob } }) => {
  test.setTimeout((TEN + 12) * MINUTE);
  await createAccount(alice, 'Alice');
  await createAccount(bob, 'Bob');
  await setUsername(alice, `first_${tag}`);
  await expect(text(alice, `Active: @first_${tag}`).first()).toBeVisible({ timeout: MINUTE });
  await expect.poll(onServers, { timeout: MINUTE }).toEqual(both(`first_${tag} 0`));
  await block(alice, bob, `first_${tag}`);
  await expect.poll(() => onServers().some((has) => has === `first_${tag} 1`), { timeout: MINUTE }).toBe(true);

  say('fail 500 * /v1/handles');
  const began = { all: asked(alice, USERNAMES), unblocks: asked(alice, UNBLOCK) };
  await unblock(alice);
  await setUsername(alice, `second_${tag}`);
  const looks = await count(alice, began, 'refuses');
  // The user asked for it just now, so it tries every 10 to 20 seconds, never faster.
  expect(looks).toBeGreaterThan(0);
  expect(looks).toBeLessThanOrEqual(TEN * 6 + 2);
  const [failing, working] = onServers();
  expect(failing).toContain(`first_${tag}`);
  expect(working).toBe(`second_${tag} 0`);
  say('');
  await arrives(`second_${tag}`, 2);
  await openTab(alice, 'You');
  await expect(text(alice, `Active: @second_${tag}`).first()).toBeVisible({ timeout: MINUTE });
  // Bob can ask again.
  await askByUsername(bob, `second_${tag}`);
  await openTab(alice, 'Chats');
  await expect(text(alice, '1 contact request')).toBeVisible({ timeout: MINUTE });
});

test('one that stays silent long after that is asked less and less, and gets both in the end', async ({ phones: { alice, bob } }) => {
  test.setTimeout((TEN + 40) * MINUTE);
  await text(alice, '1 contact request').tap();
  await text(alice, 'Block').tap();
  await expect(text(alice, 'Block')).not.toBeVisible();
  await expect.poll(() => onServers().some((has) => has === `second_${tag} 1`), { timeout: MINUTE }).toBe(true);

  say('hold 90 * /v1/handles');
  const began = { all: asked(alice, USERNAMES), unblocks: asked(alice, UNBLOCK) };
  // As if the user had asked for it a while ago: only what was asked for lately is tried every few seconds.
  moveClocks([alice], -(URGENT + 1));
  try {
    await unblock(alice);
    await setUsername(alice, `third_${tag}`);
    await wait(5_000);
  } finally {
    restoreClocks([alice]);
  }
  const looks = await count(alice, began, 'is silent');
  // The request may only have been on the other server, so only the username says for sure that nothing got through.
  expect(onServers()[0]).toContain(`second_${tag}`);
  expect(onServers()[1]).toBe(`third_${tag} 0`);
  // After each failed look twice as long: 1 to 2 minutes, 2 to 4, 4 to 8. The first ones are from while the clock was behind.
  expect(looks).toBeGreaterThan(0);
  expect(looks).toBeLessThanOrEqual(6);
  say('');
  // The next look can be 16 minutes away, and a server that was silent counts as down for a while.
  await arrives(`third_${tag}`, 25);
  await openTab(alice, 'You');
  await expect(text(alice, `Active: @third_${tag}`).first()).toBeVisible({ timeout: MINUTE });
});
