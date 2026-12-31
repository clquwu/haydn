import { APP, expect, test, type Phone } from './support/phones';
import { adb, field, fill, joinSpace, openChannel, openTab, send, servers, tapAdd, tapInSheet, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';

// Needs Alice and Bob from 1-chat.test.ts. Restores Bob's account twice, without the file `records-soon`: the Spaces then open
// over some hours, or at once for somebody who doesn't want to wait.
const HUBS = [process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788', process.env.HAYDN_HUB2_URL ?? 'http://10.0.2.2:8789'];
const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const tag = Date.now().toString(36).slice(-4);
const [theirs, own] = [`Guest ${tag}`, `Mine ${tag}`];
const LATER = 'Your Spaces open over the next hours, so they’re harder to connect.';
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
let words = '';

test.describe.configure({ mode: 'serial' });
test.skip(!!process.env.HAYDN_HUB_URL && !process.env.HAYDN_LOCAL_HTTPS, 'Needs both local servers.');
test.afterAll(() => { for (const hub of ['space', 'space2']) servers('resume', hub); });

const tap = (phone: Phone, label: string, last = false) => tapInSheet(phone, last ? text(phone, label).last() : text(phone, label).first());
async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  for (let i = 0; i < 4 && await phone.screen.getByLabel('Drag handle').isVisible(); i++) {
    adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
    await wait(1);
  }
}
async function showChannels(phone: Phone) {
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
}
async function openSpace(phone: Phone, name: string) {
  await openTab(phone, 'Spaces');
  await showChannels(phone);
  await text(phone, name).first().tap();
  await openChannel(phone, 'general');
}

/** Makes a Space on `hub`, and returns the link to it. */
async function create(phone: Phone, name: string, hub: string, myName: string) {
  await openTab(phone, 'Spaces');
  await showChannels(phone);
  await tapAdd(phone);
  await text(phone, 'Create Space').first().tap();
  await fill(field(phone, 0), name);
  await fill(field(phone, 2), myName);
  await fill(field(phone, 3), hub);
  await phone.screen.keyboard.hide();
  await text(phone, 'Create Space').last().tap();
  await expect(text(phone, name).first()).toBeVisible({ timeout: 45_000 });
  await showChannels(phone);
  await text(phone, 'Invite').first().tap();
  const id = await text(phone, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(phone, /^[0-9a-f]{24}$/).getText();
  await closeSheet(phone);
  return `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(hub)}`;
}

async function restore(bob: Phone) {
  emptyPhone(bob, false);
  await restoreFrom(bob, 'Bob', words, RELAY);
  await openTab(bob, 'Spaces');
  await expect(text(bob, LATER)).toBeVisible({ timeout: 60_000 });
  for (const name of [theirs, own]) await expect(text(bob, name)).not.toBeVisible();
}

test('a new Space of my own says that it is not in the backup yet, and can be saved at once', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  adb(bob, 'shell', `run-as ${APP} rm -f files/records-soon`);
  await joinSpace(bob, theirs, await create(alice, theirs, HUBS[0], 'Alice'));
  const link = await create(bob, own, HUBS[1], 'Bob Boss');
  await joinSpace(alice, own, link);
  await openSpace(bob, own);
  await bob.screen.getByLabel('Space info and members').first().tap();
  await expect(text(bob, /^This Space isn’t in your backup yet\./)).toBeVisible({ timeout: 30_000 });
  await tap(bob, 'Back up now');
  await expect(text(bob, /^This Space isn’t in your backup yet\./)).not.toBeVisible({ timeout: 60_000 });
  await closeSheet(bob);
  words = await readWords(bob);
});

test('all Spaces from a backup open at once when asked to, and mine is still mine', async ({ phones: { alice, bob } }) => {
  test.setTimeout(420_000);
  await restore(bob);
  await text(bob, 'Open all now').tap();
  for (const name of [theirs, own]) await expect(text(bob, name).first()).toBeVisible({ timeout: 90_000 });
  await expect(text(bob, LATER)).not.toBeVisible();
  for (const name of [theirs, own]) {
    await openSpace(bob, name);
    await openSpace(alice, name);
    await send(bob, `Back in ${name}`);
    await expect(text(alice, `Back in ${name}`)).toBeVisible({ timeout: 60_000 });
  }
  await expect(text(alice, 'Bob Boss').first()).toBeVisible();
  await bob.screen.keyboard.hide();
  await bob.screen.getByLabel('Space info and members').first().tap();
  await tap(bob, 'Channel settings');
  const topic = bob.screen.getByRole('textfield');
  for (let i = 0; i < 6 && await topic.count() < 2; i++) await bob.screen.swipe('up');
  await fill(topic.nth(1), `Still mine ${tag}`);
  await bob.screen.keyboard.hide();
  await tap(bob, 'Save channel');
  await expect(text(bob, 'Channel settings saved.')).toBeVisible({ timeout: 45_000 });
  await closeSheet(bob);
});

test('with one server off the others open, and that one opens with a tap once it is back', async ({ phones: { bob } }) => {
  test.setTimeout(420_000);
  servers('pause', 'space2');
  await restore(bob);
  await text(bob, 'Open all now').tap();
  await expect(text(bob, theirs).first()).toBeVisible({ timeout: 60_000 });
  // Android's own short notice says that one server doesn't answer. Tests can't read those.
  await expect(text(bob, 'Opening…')).not.toBeVisible({ timeout: 90_000 });
  await expect(text(bob, own)).not.toBeVisible();
  await showChannels(bob);
  await text(bob, 'Add').first().tap();
  const waiting = text(bob, /^Space on /).first();
  await expect(waiting).toBeVisible();
  await expect(text(bob, 'From your backup. Its server hasn’t answered yet.')).toBeVisible();
  servers('resume', 'space2');
  await expect.poll(async () => {
    if (await text(bob, own).first().isVisible()) return true;
    const again = text(bob, 'Try again').first();
    if (!(await again.isVisible())) await waiting.tap().catch(() => {});
    if (await again.isVisible()) await again.tap().catch(() => {});
    await wait(3);
    return text(bob, own).first().isVisible();
  }, { timeout: 120_000 }).toBe(true);
});
