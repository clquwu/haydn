import { spawnSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, openChannel, openTab, send, servers, text } from './support/haydn';

// Needs Alice and Bob from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts. Makes Spaces of its own.
const FIRST = 'http://10.0.2.2:8788';
const SECOND = 'http://10.0.2.2:8789';
const tag = Date.now().toString(36).slice(-4);
const club = `Leaving ${tag}`;

const folder = (hub: 'space' | 'space2', id: string) => join(__dirname, `../.run/${hub}-data/spaces`, id);
const stored = (hub: 'space' | 'space2', id: string, message: string) =>
  spawnSync('grep', ['-rq', message, folder(hub, id)]).status === 0;

test.describe.configure({ mode: 'serial' });
test.afterAll(() => { for (const name of ['space', 'space2']) servers('resume', name); });

/** Taps something in the open sheet that may be below the visible part. */
async function tap(phone: Phone, label: string, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  for (let i = 0; i < 8 && !(await found.isVisible()); i++) await phone.screen.swipe('up');
  await found.tap();
}

async function openHubSettings(phone: Phone) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').first().tap();
  await tap(phone, 'Hub settings');
}

async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}

/** Taps a red button and the same words in the dialog it opens. */
async function confirm(phone: Phone, label: string, lastRow = false) {
  await tap(phone, label, lastRow);
  await expect(text(phone, `${label}?`)).toBeVisible();
  await text(phone, label).last().tap();
}

async function createSpace(phone: Phone, name: string) {
  await openTab(phone, 'Spaces');
  await text(phone, 'Add').first().tap();
  await text(phone, 'Create Space').first().tap();
  await fill(phone.screen.getByRole('textfield').first(), name);
  await fill(phone.screen.getByRole('textfield').last(), FIRST);
  await phone.screen.keyboard.hide();
  await text(phone, 'Create Space').last().tap();
  await text(phone, 'Invite').first().tap();
  const id = await text(phone, /^sp-[0-9a-f]{24}$/).getText();
  const code = await text(phone, /^[0-9a-f]{24}$/).getText();
  await phone.screen.getByLabel('Close sheet').first().tap();
  return { id, code };
}

/** The owner's hub settings: the last field holds the hubs for all Spaces, the one above it adds a hub to this Space. */
async function addSecondHub(phone: Phone) {
  await openHubSettings(phone);
  const button = text(phone, 'Add backup hub');
  for (let i = 0; i < 8 && !(await button.isVisible()); i++) await phone.screen.swipe('up');
  const fields = phone.screen.getByRole('textfield');
  await fill(fields.nth((await fields.count()) - 2), SECOND);
  await phone.screen.keyboard.hide();
  await tap(phone, 'Add backup hub');
  await expect(text(phone, 'Hub added.')).toBeVisible({ timeout: 30_000 });
}

let id = '';

test('the owner adds a hub, and a member is asked before using it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  const made = await createSpace(alice, club);
  id = made.id;
  await openTab(bob, 'Spaces');
  await bob.openUrl(`haydn://space/${id}?code=${made.code}&hub=${encodeURIComponent(FIRST)}`);
  await text(bob, 'Join Space').last().tap();
  await expect(text(bob, '2 members')).toBeVisible();
  await openChannel(alice, 'general');
  await openChannel(bob, 'general');
  await send(alice, `Before the move ${tag}`);
  await expect(text(bob, `Before the move ${tag}`)).toBeVisible({ timeout: 30_000 });

  await addSecondHub(alice);
  await expect(text(bob, 'Use another server?')).toBeVisible({ timeout: 60_000 });
  await expect(text(bob, SECOND)).toBeVisible();
  await text(bob, 'Use it').tap();
  await expect.poll(() => stored('space2', id, `Before the move ${tag}`), { timeout: 80_000 }).toBe(true);
});

test('the Space moves to the other hub, and the member follows', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  await tap(alice, 'Make main hub');
  await expect(text(alice, 'The Space moved. Members follow by themselves.')).toBeVisible({ timeout: 30_000 });
  // The new main hub is listed first, so the last button belongs to the old one.
  await confirm(alice, 'Remove hub', true);
  await expect(text(alice, 'Hub removed.')).toBeVisible({ timeout: 30_000 });
  await expect.poll(() => stored('space', id, `Before the move ${tag}`), { timeout: 20_000 }).toBe(false);
  await closeSheet(alice);
  await openChannel(alice, 'general');
  await send(alice, `After the move ${tag}`);
  await expect(text(bob, `After the move ${tag}`)).toBeVisible({ timeout: 60_000 });
  await expect(text(bob, `Before the move ${tag}`)).toBeVisible();
  await send(bob, `I followed ${tag}`);
  await expect(text(alice, `I followed ${tag}`)).toBeVisible({ timeout: 30_000 });
  expect(stored('space2', id, `I followed ${tag}`)).toBe(true);
});

test('a deleted Space disappears for everybody', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await alice.screen.getByLabel('Space info and members').first().tap();
  await confirm(alice, 'Delete Space');
  await expect(text(alice, `“${club}” was deleted`)).toBeVisible({ timeout: 30_000 });
  await expect(text(alice, 'All of its servers have deleted it.')).toBeVisible();
  await text(alice, 'OK').tap();
  await expect(text(bob, `“${club}” was deleted`)).toBeVisible({ timeout: 60_000 });
  await expect(text(bob, 'Its owner deleted it, so nobody can open it any more.')).toBeVisible();
  await text(bob, 'OK').tap();
  expect(existsSync(folder('space2', id))).toBe(false);
  // Long enough for the phones to ask the hubs again.
  await new Promise((done) => setTimeout(done, 25_000));
  for (const phone of [alice, bob]) await expect(text(phone, club)).not.toBeVisible();
});

test('a hub that is away deletes the Space once it is back', async ({ phones: { alice } }) => {
  test.setTimeout(260_000);
  const second = await createSpace(alice, `Away ${tag}`);
  await openChannel(alice, 'general');
  await addSecondHub(alice);
  await expect.poll(() => existsSync(folder('space2', second.id)), { timeout: 80_000 }).toBe(true);
  await closeSheet(alice);
  servers('pause', 'space2');
  await alice.screen.getByLabel('Space info and members').first().tap();
  await confirm(alice, 'Delete Space');
  await expect(text(alice, `“Away ${tag}” was deleted`)).toBeVisible({ timeout: 90_000 });
  await expect(text(alice, /haven’t confirmed it yet/)).toBeVisible();
  await expect(text(alice, new RegExp(SECOND))).toBeVisible();
  await text(alice, 'OK').tap();
  servers('resume', 'space2');
  // The app asks again every half hour, and soon after a start.
  adb(alice, 'shell', 'am', 'force-stop', APP);
  await alice.launchApp(APP);
  await expect(alice.screen.getByLabel('New chat').or(text(alice, 'Spaces')).first()).toBeVisible();
  await expect.poll(() => existsSync(folder('space2', second.id)), { timeout: 100_000 }).toBe(false);
});
