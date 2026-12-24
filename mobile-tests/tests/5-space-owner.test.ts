import { expect, test, type Phone } from './support/phones';
import { adb, openChannel, openTab, send, text } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, which Alice owns and Bob has joined.
const SCREEN_BOTTOM = 2200;
const tag = Date.now().toString(36).slice(-4);

async function tap(phone: Phone, label: string | RegExp, last = false) {
  // The button in the question that asks again. Until that is open, this would tap the first one once more.
  if (last) await expect(text(phone, 'Cancel')).toBeVisible();
  const found = last ? text(phone, label).last() : text(phone, label).first();
  await found.scrollIntoViewIfNeeded();
  // A tap on the last strip of the screen goes to Android's own bar.
  const box = await found.boundingBox();
  if (box && box.y + box.height > SCREEN_BOTTOM) await phone.screen.swipe('up');
  await found.tap();
}

async function openInfo(phone: Phone, section: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').tap();
  await tap(phone, section);
}

async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  // A sheet stays open while something is being saved, and ignores the back button.
  await expect(phone.screen.getByLabel('Close Space info')).toBeEnabled();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}

test.beforeAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) { await openTab(phone, 'Spaces'); await openChannel(phone, 'general'); }
});

test('unread posts are counted until the channel is opened', async ({ phones: { alice, bob } }) => {
  await openChannel(bob, 'announcements');
  await bob.screen.getByLabel('Show channels or swipe right').tap();
  await send(alice, `New 1 ${tag}`);
  await send(alice, `New 2 ${tag}`);
  await expect(bob.screen.getByLabel('2 unread').first()).toBeVisible({ timeout: 30_000 });
  await openChannel(bob, 'general');
  await expect(text(bob, `New 2 ${tag}`)).toBeVisible();
  await bob.screen.getByLabel('Show channels or swipe right').tap();
  await expect(bob.screen.getByLabel('unread', { exact: false })).not.toBeVisible();
  // Long enough for the list to ask the hub again.
  await new Promise((done) => setTimeout(done, 8_000));
  await expect(bob.screen.getByLabel('unread', { exact: false })).not.toBeVisible();
});

test('older posts load in a long channel', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  for (let i = 1; i <= 55; i++) await send(alice, `Post ${i} ${tag}`);
  // A new install holds only the latest page, like a phone that joins today.
  await openChannel(bob, 'general');
  await expect(text(bob, `Post 55 ${tag}`)).toBeVisible({ timeout: 30_000 });
  const older = text(bob, `Post 1 ${tag}`);
  for (let i = 0; i < 25 && !(await older.isVisible()); i++) {
    if (await text(bob, 'Load older messages').first().isVisible()) await text(bob, 'Load older messages').first().tap();
    await bob.screen.swipe('down');
  }
  await expect(older).toBeVisible();
});

test('a moderator can move people on and off the stage', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    const channels = phone.screen.getByLabel('Show channels or swipe right');
    if (await channels.isVisible()) await channels.tap();
    await text(phone, 'town-hall').first().tap();
    await expect(phone.screen.getByLabel('Leave voice channel')).toBeVisible();
    await openChannel(phone, 'general');
  }
  await openInfo(alice, 'Audio stage');
  await openInfo(bob, 'Audio stage');
  const press = async (label: string) => {
    const button = alice.screen.getByLabel(label);
    await button.scrollIntoViewIfNeeded();
    await button.tap();
  };
  await press('Move to audience, Bob');
  await tap(bob, 'Raise hand');
  await expect(text(bob, 'Lower hand')).toBeVisible();
  await expect(text(alice, /Bob.*hand/i).first()).toBeVisible();
  await press('Invite to speak, Bob');
  await expect(text(bob, 'Raise hand')).not.toBeVisible();
  await press('Mute Bob');
  await expect(alice.screen.getByLabel('Unmute Bob')).toBeVisible();
  await press('Unmute Bob');
  for (const phone of [alice, bob]) {
    await closeSheet(phone);
    const channels = phone.screen.getByLabel('Show channels or swipe right');
    if (await channels.isVisible()) await channels.tap();
    await phone.screen.getByLabel('Leave voice channel').tap();
  }
});

test('a Space can be handed to another owner and back', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  for (const [from, to, name] of [[alice, bob, 'Bob'], [bob, alice, 'Alice']] as const) {
    await openChannel(from, 'general');
    await openInfo(from, 'Members');
    await tap(from, name);
    await tap(from, 'Transfer ownership');
    await tap(from, 'Transfer ownership', true);
    await expect(text(from, 'Ownership transferred.')).toBeVisible();
    await closeSheet(from);
    // The new owner's phone has to notice by itself.
    await openChannel(to, 'general');
    await new Promise((done) => setTimeout(done, 22_000));
  }
  await openChannel(alice, 'general');
  await openInfo(alice, 'Members');
  await tap(alice, 'Bob');
  // Below the roles, of which there can be many.
  for (let i = 0; i < 4 && !(await text(alice, 'Transfer ownership').first().isVisible()); i++) await alice.screen.swipe('up');
  await expect(text(alice, 'Transfer ownership').first()).toBeVisible();
  // Its close button is out of sight now.
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(alice.screen.getByLabel('Drag handle')).not.toBeVisible();
});
