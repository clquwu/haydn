import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, fillInSheet, joinSpace, openChannel, openTab, pushFixture, send, tapInSheet, tapNewestPhoto, text } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, which Alice owns and Bob has joined. Here an admin who isn't the
// owner changes things.
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const tag = Date.now().toString(36).slice(-4);
const role = `Boss ${tag}`;
const channel = `admin-${tag}`;
const space = `Led by Bob ${tag}`;
test.describe.configure({ mode: 'serial' });

async function tap(phone: Phone, label: string | RegExp, last = false) {
  await tapInSheet(phone, last ? text(phone, label).last() : text(phone, label).first());
}
async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}
async function openInfo(phone: Phone, section?: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').first().tap();
  await expect(text(phone, 'Roles').first()).toBeVisible();
  if (section) await tap(phone, section);
}
async function showChannels(phone: Phone) {
  await phone.screen.keyboard.hide();
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
}
/** The Space info says so if a server shows something that no admin signed. */
async function allSigned(...phones: Phone[]) {
  for (const phone of phones) {
    await openInfo(phone);
    await expect(text(phone, /no admin signed/)).not.toBeVisible();
    await closeSheet(phone);
  }
}

test.beforeAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
  }
});

test('the owner makes somebody an admin', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openInfo(alice, 'Roles');
  await fillInSheet(alice, alice.screen.getByRole('textfield').first(), role);
  await alice.screen.keyboard.hide();
  await tap(alice, 'Admin', true);
  await tap(alice, 'Create role');
  await expect(text(alice, 'Role created. Open Members to assign it.')).toBeVisible();
  await closeSheet(alice);
  await openInfo(alice, 'Members');
  await tap(alice, 'Bob');
  await tap(alice, role, true);
  await tap(alice, 'Save roles');
  await expect(text(alice, 'Roles saved.')).toBeVisible();
  await closeSheet(alice);
  await showChannels(bob);
  await expect(bob.screen.getByLabel('Create channel')).toBeVisible({ timeout: 60_000 });
  await allSigned(alice);
});

test('what the admin changes about channels reaches the owner', async ({ phones: { alice, bob } }) => {
  test.setTimeout(360_000);
  await showChannels(bob);
  await bob.screen.getByLabel('Create channel').tap();
  await fill(bob.screen.getByRole('textfield').first(), channel);
  await bob.screen.keyboard.hide();
  await tap(bob, 'Create Channel', true);
  await openChannel(alice, channel);
  await openChannel(bob, channel);
  await send(bob, `First here ${tag}`);
  await expect(text(alice, `First here ${tag}`)).toBeVisible({ timeout: 30_000 });

  await openInfo(bob, 'Channel settings');
  await fillInSheet(bob, bob.screen.getByRole('textfield').nth(1), `Topic by Bob ${tag}`);
  await bob.screen.keyboard.hide();
  await tap(bob, /^1\smin$/);
  await tap(bob, 'Save channel');
  await expect(text(bob, 'Channel settings saved.')).toBeVisible({ timeout: 30_000 });
  await closeSheet(bob);
  await expect(text(alice, `Topic by Bob ${tag}`)).toBeVisible({ timeout: 60_000 });

  const top = async (name: string) => (await text(alice, name).first().boundingBox())!.y;
  await showChannels(alice);
  const before = await top('announcements') < await top('general');
  await openInfo(bob, 'Order and categories');
  await bob.screen.getByLabel(before ? 'Move #announcements down' : 'Move #announcements up').tap();
  await tap(bob, 'Save order');
  await expect(text(bob, 'Order saved.')).toBeVisible();
  await closeSheet(bob);
  await expect.poll(async () => await top('announcements') < await top('general'), { timeout: 60_000 }).toBe(!before);
  await openChannel(alice, 'general');
  await allSigned(alice, bob);
});

test('name, icon, roles and the invite by an admin reach the owner', async ({ phones: { alice, bob } }) => {
  test.setTimeout(360_000);
  await openChannel(bob, 'general');
  pushFixture(bob, 'photo.png', '/sdcard/Pictures/haydn-admin.png');
  await openInfo(bob, 'Name and icon');
  await fill(bob.screen.getByLabel('Space name'), space);
  await bob.screen.keyboard.hide();
  await tap(bob, 'Choose an icon');
  await tapNewestPhoto(bob, 'haydn-admin.png');
  await expect(text(bob, 'Change icon')).toBeVisible();
  await tap(bob, 'Save Space');
  await expect(text(bob, 'Space saved.')).toBeVisible();
  await closeSheet(bob);
  await showChannels(alice);
  await expect(text(alice, space).first()).toBeVisible({ timeout: 60_000 });

  await openInfo(bob, 'Roles');
  await fillInSheet(bob, bob.screen.getByRole('textfield').first(), `Guests ${tag}`);
  await bob.screen.keyboard.hide();
  await tap(bob, 'Create role');
  await expect(text(bob, 'Role created. Open Members to assign it.')).toBeVisible();
  await closeSheet(bob);
  await openChannel(alice, 'general');
  await openInfo(alice, 'Roles');
  await expect(text(alice, `Guests ${tag}`).first()).toBeVisible({ timeout: 60_000 });
  await closeSheet(alice);
  await openInfo(bob, 'Roles');
  await tap(bob, `Guests ${tag}`);
  await tap(bob, 'Delete role');
  await tap(bob, 'Delete role', true);
  await expect(text(bob, 'Role deleted.')).toBeVisible();
  await closeSheet(bob);

  const code = async (phone: Phone) => {
    await showChannels(phone);
    await text(phone, 'Invite').first().tap();
    const found = await text(phone, /^[0-9a-f]{24}$/).getText();
    await closeSheet(phone);
    return found;
  };
  const old = await code(alice);
  await showChannels(bob);
  await text(bob, 'Invite').first().tap();
  await tap(bob, 'Rotate invite link');
  await expect(text(bob, 'Cancel')).toBeVisible();
  await tap(bob, 'Rotate invite link', true);
  await expect(text(bob, 'Invite link rotated.')).toBeVisible();
  await closeSheet(bob);
  const fresh = await code(bob);
  expect(fresh).not.toBe(old);
  await expect.poll(() => code(alice), { timeout: 60_000 }).toBe(fresh);
  for (const phone of [alice, bob]) await openChannel(phone, 'general');
  await allSigned(alice, bob);
});

test('what an admin set stays when they leave', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await showChannels(alice);
  await text(alice, 'Invite').first().tap();
  const id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await closeSheet(alice);
  await openInfo(bob, 'Leave Space');
  await expect(text(bob, 'Cancel')).toBeVisible();
  await tap(bob, 'Leave Space', true);
  await expect(text(bob, space)).not.toBeVisible({ timeout: 45_000 });
  adb(alice, 'shell', `am force-stop ${APP}`);
  await alice.launchApp(APP);
  await openTab(alice, 'Spaces');
  await showChannels(alice);
  await expect(text(alice, space).first()).toBeVisible({ timeout: 60_000 });
  await openChannel(alice, channel);
  await expect(text(alice, `Topic by Bob ${tag}`)).toBeVisible();
  await allSigned(alice);
  // Somebody who joins now checks every signature from the beginning, also those of an admin who left.
  await joinSpace(bob, space, `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`);
  await openChannel(bob, 'general');
  await allSigned(bob);
  await send(bob, `Here again ${tag}`);
  await openChannel(alice, 'general');
  await expect(text(alice, `Here again ${tag}`)).toBeVisible({ timeout: 45_000 });
});
