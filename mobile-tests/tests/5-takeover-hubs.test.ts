import { spawnSync } from 'node:child_process';
import { join } from 'node:path';
import { expect, test, type Phone } from './support/phones';
import { adb, fill, joinSpace, openChannel, openTab, send, servers, tapAdd, text } from './support/haydn';

// Needs Alice and Bob from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts. Makes a Space of its own on both hubs.
const hubs = ['http://10.0.2.2:8788', 'http://10.0.2.2:8789'];
const tag = Date.now().toString(36).slice(-4);
const name = `Owners ${tag}`;
let id = '';
const stored = (hub: 'space' | 'space2', words: string) =>
  spawnSync('grep', ['-rq', words, join(__dirname, `../.run/${hub}-data/spaces`, id)]).status === 0;

test.describe.configure({ mode: 'serial' });
test.skip(!!process.env.HAYDN_HUB_URL, 'Needs both local servers.');
test.afterAll(() => { for (const hub of ['space', 'space2']) servers('resume', hub); });

async function tap(phone: Phone, label: string, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  for (let i = 0; i < 10 && !(await found.isVisible()); i++) await phone.screen.swipe('up');
  await found.tap();
}
async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  for (let i = 0; i < 3 && await phone.screen.getByLabel('Drag handle').isVisible(); i++) {
    adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
    await new Promise((done) => setTimeout(done, 1_000));
  }
}
async function rename(phone: Phone, topic: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').first().tap();
  await tap(phone, 'Channel settings');
  const field = phone.screen.getByRole('textfield');
  for (let i = 0; i < 6 && await field.count() < 2; i++) await phone.screen.swipe('up');
  await fill(field.nth(1), topic);
  await phone.screen.keyboard.hide();
  await tap(phone, 'Save channel');
  await expect(text(phone, 'Channel settings saved.')).toBeVisible({ timeout: 45_000 });
  await closeSheet(phone);
}

test('a new owner takes over on both hubs', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), name);
  await fill(alice.screen.getByRole('textfield').last(), hubs[0]);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await alice.screen.getByLabel('Close sheet').first().tap();
  if (!(await text(alice, '2 hubs').isVisible())) {
    await alice.screen.getByLabel('Space info and members').first().tap();
    await tap(alice, 'Hub settings');
    const add = text(alice, 'Add backup hub');
    for (let i = 0; i < 8 && !(await add.isVisible()); i++) await alice.screen.swipe('up');
    const fields = alice.screen.getByRole('textfield');
    await fill(fields.nth((await fields.count()) - 2), hubs[1]);
    await alice.screen.keyboard.hide();
    await tap(alice, 'Add backup hub');
    await expect(text(alice, 'Hub added.')).toBeVisible({ timeout: 30_000 });
    await closeSheet(alice);
  }
  await joinSpace(bob, name, `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(hubs[0])}&hub2=${encodeURIComponent(hubs[1])}`);
  for (const phone of [alice, bob]) await openChannel(phone, 'general');
  await send(alice, `Mine for now ${tag}`);
  await expect.poll(() => stored('space2', `Mine for now ${tag}`), { timeout: 90_000 }).toBe(true);

  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Space info and members').tap();
  await tap(alice, 'Members');
  await tap(alice, 'Bob');
  await tap(alice, 'Transfer ownership');
  await tap(alice, 'Transfer ownership', true);
  await expect(text(alice, 'Ownership transferred.')).toBeVisible();
  await closeSheet(alice);
  await send(bob, `Mine now ${tag}`);
  await expect.poll(() => stored('space2', `Mine now ${tag}`), { timeout: 90_000 }).toBe(true);

  // Only the second hub answers, and it has to know who the owner is.
  servers('pause', 'space');
  await send(bob, `On the second ${tag}`);
  await expect(text(alice, `On the second ${tag}`)).toBeVisible({ timeout: 60_000 });
  await rename(bob, `Topic by Bob ${tag}`);
  await expect.poll(() => stored('space2', `Topic by Bob ${tag}`), { timeout: 60_000 }).toBe(true);
});

test('what was changed on one hub reaches the other when it is back', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  servers('resume', 'space');
  await send(alice, `Both again ${tag}`);
  await expect(text(bob, `Both again ${tag}`)).toBeVisible({ timeout: 60_000 });
  await expect.poll(() => stored('space', `Topic by Bob ${tag}`), { timeout: 120_000 }).toBe(true);
  await expect.poll(() => stored('space', `On the second ${tag}`), { timeout: 60_000 }).toBe(true);
  servers('pause', 'space2');
  await send(bob, `Home ${tag}`);
  await expect(text(alice, `Home ${tag}`)).toBeVisible({ timeout: 60_000 });
  for (const phone of [alice, bob]) for (const words of ['On the second', 'Both again', 'Home']) await expect(text(phone, `${words} ${tag}`)).toHaveCount(1);
});
