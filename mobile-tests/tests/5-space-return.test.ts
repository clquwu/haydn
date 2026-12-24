import { spawnSync } from 'node:child_process';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, joinSpace, openActions, openChannel, openTab, send, servers, text, tapAdd } from './support/haydn';

// Needs Alice and Bob from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts. Makes a Space of its own.
const FIRST = 'http://10.0.2.2:8788';
const SECOND = 'http://10.0.2.2:8789';
const tag = Date.now().toString(36).slice(-4);
const name = `Return ${tag}`;
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
let id = '';
const stored = (hub: 'space' | 'space2', message: string) =>
  spawnSync('grep', ['-rq', message, join(__dirname, `../.run/${hub}-data/spaces`, id)]).status === 0;

test.describe.configure({ mode: 'serial' });
test.skip(!!process.env.HAYDN_HUB_URL, 'Needs both local servers.');
test.afterAll(() => servers('servers'));

async function tap(phone: Phone, label: string, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  for (let i = 0; i < 8 && !(await found.isVisible()); i++) await phone.screen.swipe('up');
  await found.tap();
}

async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}

/** Alice moves the Space to `hub` and takes the other one off. */
async function moveTo(alice: Phone, hub: string, there: 'space' | 'space2', message: string) {
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Space info and members').first().tap();
  await tap(alice, 'Hub settings');
  const button = text(alice, 'Add backup hub');
  for (let i = 0; i < 8 && !(await button.isVisible()); i++) await alice.screen.swipe('up');
  const fields = alice.screen.getByRole('textfield');
  await fill(fields.nth((await fields.count()) - 2), hub);
  await alice.screen.keyboard.hide();
  await tap(alice, 'Add backup hub');
  await expect(text(alice, 'Hub added.')).toBeVisible({ timeout: 30_000 });
  await expect.poll(() => stored(there, message), { timeout: 80_000 }).toBe(true);
  await tap(alice, 'Make main hub');
  await expect(text(alice, 'The Space moved. Members follow by themselves.')).toBeVisible({ timeout: 30_000 });
  await tap(alice, 'Remove hub', true);
  await expect(text(alice, 'Remove hub?')).toBeVisible();
  await text(alice, 'Remove hub').last().tap();
  await expect(text(alice, 'Hub removed.')).toBeVisible({ timeout: 30_000 });
  await closeSheet(alice);
  await openChannel(alice, 'general');
}

test('a phone that was off while a Space moved away and back sees every change', async ({ phones: { alice, bob } }) => {
  test.setTimeout(420_000);
  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), name);
  await fill(alice.screen.getByRole('textfield').last(), FIRST);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await alice.screen.getByLabel('Close sheet').first().tap();
  await joinSpace(bob, name, `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(FIRST)}`);
  for (const phone of [alice, bob]) await openChannel(phone, 'general');
  for (const word of ['Stays', 'Goes', 'Reacted']) {
    await send(alice, `${word} ${tag}`);
    await expect(text(bob, `${word} ${tag}`)).toBeVisible({ timeout: 30_000 });
  }

  adb(bob, 'shell', 'am', 'force-stop', APP);
  await moveTo(alice, SECOND, 'space2', `Reacted ${tag}`);
  await send(alice, `Elsewhere ${tag}`);
  await openActions(alice, `Goes ${tag}`);
  await alice.screen.getByLabel('Delete message').tap();
  await text(alice, 'Delete').last().tap();
  await expect(text(alice, `Goes ${tag}`)).not.toBeVisible();
  await openActions(alice, `Reacted ${tag}`);
  await text(alice, '👍').tap();
  await expect.poll(() => stored('space2', `Elsewhere ${tag}`), { timeout: 30_000 }).toBe(true);
  await moveTo(alice, FIRST, 'space', `Elsewhere ${tag}`);
  await send(alice, `Home again ${tag}`);

  await bob.launchApp(APP);
  await openTab(bob, 'Spaces');
  await text(bob, name).first().tap();
  await openChannel(bob, 'general');
  for (const word of ['Home again', 'Elsewhere', 'Reacted', 'Stays']) {
    await expect(text(bob, `${word} ${tag}`)).toHaveCount(1, { timeout: 90_000 });
  }
  await expect(text(bob, `Goes ${tag}`)).not.toBeVisible();
  await expect(text(bob, /^👍/).first()).toBeVisible();
  await send(bob, `Bob is here ${tag}`);
  await expect(text(alice, `Bob is here ${tag}`)).toHaveCount(1, { timeout: 60_000 });
  await wait(20);
  for (const phone of [alice, bob]) await expect(text(phone, `Bob is here ${tag}`)).toHaveCount(1);
});
