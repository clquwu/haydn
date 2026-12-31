import { existsSync, rmSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, openChat, openTab, text } from './support/haydn';
import { keepIfSlow } from './support/slow';

// Needs the chat from 1-chat.test.ts, and relays built with the feature `lying-relay` that know `hold` and `fail`: HAYDN_HOLDS=yes.
// Whatever a server does with everything else, a message that is there has to be shown.
const run = join(__dirname, '../.run');
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const wanted = process.env.HAYDN_HOLDS_ONLY?.replaceAll('_', ' ').split(',');

/** What both servers do meanwhile, and how often it is tried. */
const WAYS: [name: string, rule: string, times: number][] = [
  ['refuses new accounts', 'fail 429 POST /v1/accounts/', 3],
  ['is silent about new accounts', 'hold 90 POST /v1/accounts/', 3],
  ['is silent about vouchers', 'hold 90 * /v1/vouchers', 1],
  ['refuses vouchers', 'fail 500 * /v1/vouchers', 1],
  ['is silent about usernames', 'hold 90 * /v1/handles', 1],
  ['is silent about invites', 'hold 90 * /v1/invites', 1],
  ['is silent about backups', 'hold 90 * /v1/backup', 1],
  ['refuses backups', 'fail 500 * /v1/backup', 1],
];

const say = (rule: string) => {
  for (const relay of ['relay-data', 'relay2-data']) {
    const file = join(run, relay, 'lies');
    if (rule) writeFileSync(file, `${rule}\n`);
    else if (existsSync(file)) rmSync(file);
  }
};
/** How often Bob's phone asked a server for something, so far. No IDs in these lines. */
const asked = (bob: Phone, what: string) => adb(bob, 'logcat', '-d', '-s', 'HaydnWho:*').toString().split('\n').filter((line) => line.includes(what)).length;
/** What the ways are about, as HaydnWho writes it. */
const PATHS: [RegExp, string][] = [[/accounts/, 'POST /v1/accounts/'], [/vouchers/, '/v1/vouchers'], [/usernames/, '/v1/handles'], [/invites/, '/v1/invites'], [/backups/, '/v1/backup']];

/** Phones keep three accounts ready for new chats. An invite uses one up, and with it the next one has to be made. */
async function useOneUp(bob: Phone) {
  adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  await openTab(bob, 'Chats');
  await bob.screen.getByLabel('New chat').tap();
  const another = text(bob, 'New invite');
  await expect(text(bob, 'Create one-time invite').or(another).first()).toBeVisible();
  const link = async () => (await text(bob, 'Copy link').isVisible()) ? text(bob, /^haydn:\/\//).first().getText() : '';
  const before = await link();
  await (before ? another : text(bob, 'Create one-time invite')).tap();
  await expect.poll(link, { timeout: 60_000 }).not.toBe(before);
}
const clock = (phone: Phone) => adb(phone, 'shell', 'date +%s%3N').toString().trim();

test.skip(process.env.HAYDN_HOLDS !== 'yes', 'needs servers that hold back answers');
test.beforeAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) adb(phone, 'logcat', '-G', '8M');
  await openChat(alice, 'Bob');
});
test.afterAll(() => say(''));

for (const [name, rule, times] of WAYS) {
  if (wanted && !wanted.some((one) => name.includes(one))) continue;
  test(`a message is shown soon after opening while a server ${name}`, async ({ phones: { alice, bob } }) => {
    test.setTimeout(times * 450_000);
    const taken: number[] = [];
    const during: number[] = [];
    for (let n = 1; n <= times; n++) {
      if (n === 1 && name.includes('new accounts')) {
        say(rule);
        await useOneUp(bob);
      }
      adb(bob, 'shell', `am force-stop ${APP}`);
      const path = PATHS.find(([about]) => about.test(name))![1];
      const before = asked(bob, path);
      const words = `${name.slice(0, 14)} ${n} ${tag}`;
      await alice.screen.getByRole('textfield').last().fill(words);
      await alice.screen.getByLabel('Send message').tap();
      await wait(3);
      say(rule);
      try {
        const opened = Date.now();
        console.log(`HELD ${name} ${n}: opens at ${clock(bob)}`);
        adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
        const there = await expect(text(bob, new RegExp(words)).first()).toBeVisible({ timeout: 120_000 }).then(() => true, () => false);
        taken.push(there ? Date.now() - opened : Infinity);
        keepIfSlow(`${name} ${n}`, Date.now() - opened, { alice, bob });
        console.log(`HELD ${name} ${n}: ${there ? `${taken.at(-1)} ms` : 'NOT THERE after 120 s'}`);
        // One more that arrives while the servers still hold back something.
        await wait(Math.max(0, 6 - (Date.now() - opened) / 1_000));
        await alice.screen.getByRole('textfield').last().fill(`${words} b`);
        await alice.screen.getByLabel('Send message').tap();
        const sent = Date.now();
        const came = await expect(text(bob, new RegExp(`${words} b`)).first()).toBeVisible({ timeout: 120_000 }).then(() => true, () => false);
        during.push(came ? Date.now() - sent : Infinity);
        console.log(`HELD ${name} ${n}, sent later: ${came ? `${during.at(-1)} ms` : 'NOT THERE after 120 s'}`);
        // Without a question about it, the try says nothing.
        console.log(`HELD ${name} ${n}: asked ${asked(bob, path) - before} times`);
      } finally {
        say('');
      }
      // A server that was silent counts as down for a while.
      await expect(text(bob, new RegExp(words)).first()).toBeVisible({ timeout: 180_000 });
    }
    expect([...taken, ...during].filter((ms) => ms > 10_000), 'slower than 10 seconds').toEqual([]);
  });
}
