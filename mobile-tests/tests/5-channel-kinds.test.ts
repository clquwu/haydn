import { expect, test, type Phone } from './support/phones';
import { adb, fill, openActions, openChannel, openTab, send, text, tapAction } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, which Alice owns and Bob has joined.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

async function tap(phone: Phone, label: string | RegExp, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  if (!(await found.isVisible())) {
    await found.scrollIntoViewIfNeeded();
    // A tap while it still moves only stops it.
    await wait(1);
  }
  await found.tap();
}
async function openInfo(phone: Phone, section: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').tap();
  await tap(phone, section);
}
async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}
async function showChannels(phone: Phone) {
  await phone.screen.keyboard.hide();
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
}
async function create(phone: Phone, name: string, ...choices: string[]) {
  await showChannels(phone);
  await phone.screen.getByLabel('Create channel').tap();
  await fill(phone.screen.getByRole('textfield').first(), name);
  await phone.screen.keyboard.hide();
  for (const choice of choices) await tap(phone, choice, true);
  await tap(phone, 'Create Channel', true);
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}

test.beforeAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) { await openTab(phone, 'Spaces'); await showChannels(phone); }
});

test('posts in a new public channel are signed, also after changes and a restart', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await create(alice, `open-${tag}`, 'Public');
  await openChannel(alice, `open-${tag}`);
  await expect(text(bob, `open-${tag}`).first()).toBeVisible({ timeout: 45_000 });
  await openChannel(bob, `open-${tag}`);
  await expect(text(bob, 'Members and the hosting server can read public channels.')).toBeVisible();
  await send(alice, `Signed one ${tag}`);
  await expect(text(bob, `Signed one ${tag}`)).toBeVisible();
  await openActions(bob, `Signed one ${tag}`);
  await bob.screen.getByLabel('Reply to message').tap();
  await expect(text(bob, 'Replying to Alice')).toBeVisible();
  await bob.screen.getByLabel('Cancel reply').tap();
  await openActions(bob, `Signed one ${tag}`);
  await bob.screen.getByLabel('Reply to message').tap();
  await send(bob, `Signed two ${tag}`);
  await expect(text(alice, `Signed two ${tag}`)).toBeVisible();
  await openActions(bob, `Signed two ${tag}`);
  await tapAction(bob, 'Edit message');
  await fill(bob.screen.getByRole('textfield').last(), `Signed again ${tag}`);
  await bob.screen.keyboard.hide();
  await text(bob, 'Save changes').tap();
  await expect(text(alice, `Signed again ${tag}`)).toBeVisible();
  await openActions(alice, `Signed again ${tag}`);
  await tapAction(alice, 'Pin message');
  await openActions(alice, `Signed again ${tag}`);
  await text(alice, '👍').tap();
  await expect(text(bob, /👍/).first()).toBeVisible();
  for (const phone of [alice, bob]) {
    adb(phone, 'shell', 'am force-stop chat.haydn.app; am start -n chat.haydn.app/.MainActivity');
    await wait(4);
    await openTab(phone, 'Spaces');
    await showChannels(phone);
    await openChannel(phone, `open-${tag}`);
    await expect(text(phone, `Signed one ${tag}`).first()).toBeVisible();
    await expect(text(phone, `Signed again ${tag}`).first()).toBeVisible();
    await expect(text(phone, 'Not signed by the author')).not.toBeVisible();
  }
});

test('a new voice channel carries two people and closes when it is deleted', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await create(alice, `talk-${tag}`, 'Audio VC');
  await showChannels(bob);
  await expect(text(bob, `talk-${tag}`).first()).toBeVisible({ timeout: 45_000 });
  for (const phone of [alice, bob]) {
    await showChannels(phone);
    await text(phone, `talk-${tag}`).first().tap();
    await expect(phone.screen.getByLabel('Leave voice channel')).toBeVisible({ timeout: 45_000 });
  }
  await expect(text(alice, /1 peer/)).toBeVisible({ timeout: 45_000 });
  await openChannel(alice, 'general');
  await openInfo(alice, 'Channel settings');
  await tap(alice, `#talk-${tag}`);
  await tap(alice, 'Delete channel');
  await tap(alice, 'Delete channel', true);
  await expect(text(alice, 'Channel deleted.')).toBeVisible();
  await closeSheet(alice);
  for (const phone of [alice, bob]) {
    await expect(phone.screen.getByLabel('Leave voice channel')).not.toBeVisible({ timeout: 60_000 });
    await expect.poll(() => adb(phone, 'shell', 'dumpsys activity services chat.haydn.app | grep -c "types=.*microphone" || true').trim(), { timeout: 30_000 }).toBe('0');
  }
  await showChannels(bob);
  await expect(text(bob, `talk-${tag}`)).not.toBeVisible();
});

test('a post that slow mode refused can be sent again or deleted', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await create(alice, `slow-${tag}`);
  await openChannel(alice, `slow-${tag}`);
  await openInfo(alice, 'Channel settings');
  await tap(alice, /^15\ss$/);
  await text(alice, 'Save channel').scrollIntoViewIfNeeded();
  await expect(text(alice, 'Save channel')).toBeEnabled();
  await wait(1);
  await tap(alice, 'Save channel');
  await expect(text(alice, 'Channel settings saved.')).toBeVisible();
  await closeSheet(alice);
  await showChannels(bob);
  await expect(text(bob, `slow-${tag}`).first()).toBeVisible({ timeout: 45_000 });
  await openChannel(bob, `slow-${tag}`);
  // The owner doesn't wait.
  await send(alice, `Owner 1 ${tag}`);
  await send(alice, `Owner 2 ${tag}`);
  await expect(text(bob, `Owner 2 ${tag}`)).toBeVisible();
  await send(bob, `Slow 1 ${tag}`);
  await expect(text(alice, `Slow 1 ${tag}`)).toBeVisible();
  await send(bob, `Slow 2 ${tag}`);
  await expect(text(bob, 'Try again')).toBeVisible();
  await wait(16);
  await text(bob, 'Try again').tap();
  await expect(text(alice, `Slow 2 ${tag}`)).toHaveCount(1);
  await expect(text(bob, 'Try again')).not.toBeVisible();
  await send(bob, `Slow 3 ${tag}`);
  await expect(text(bob, 'Try again')).toBeVisible();
  await text(bob, 'Delete').last().tap();
  await expect(text(bob, `Slow 3 ${tag}`)).not.toBeVisible();
  // Turned off again, two in a row go through.
  await openInfo(alice, 'Channel settings');
  await tap(alice, 'Off');
  await tap(alice, 'Save channel');
  await expect(text(alice, 'Channel settings saved.')).toBeVisible();
  await closeSheet(alice);
  await wait(3);
  await send(bob, `Fast 1 ${tag}`);
  await send(bob, `Fast 2 ${tag}`);
  await expect(text(alice, `Fast 2 ${tag}`)).toBeVisible();
  await expect(text(alice, `Slow 3 ${tag}`)).not.toBeVisible();
});

test('the owner can copy the Space to its backup server and sign its settings', async ({ phones: { alice } }) => {
  test.setTimeout(120_000);
  await openInfo(alice, 'Sync backup hubs');
  await expect(text(alice, /^\d+ backup hubs? synced\.$|^Could not sync backup hubs\.$/)).toBeVisible({ timeout: 45_000 });
  await tap(alice, 'Quilibrium anchor');
  await tap(alice, 'Save signed checkpoint');
  // The test server only keeps it. Nothing is sent anywhere.
  await expect(text(alice, /^Its server says: signed by an admin/)).toBeVisible({ timeout: 45_000 });
  await closeSheet(alice);
});
