import { APP, expect, test, type Phone } from './support/phones';
import { adb, allow, arrivesBelow, offers, openActions, openChannel, openChat, openFiles, openTab, pushFixture, send, setOffline, tapAction, sendNewestPhoto, text } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, which Alice owns and Bob has joined.
const tag = Date.now().toString(36).slice(-4);
const photos = (phone: Phone) => phone.screen.getByLabel('Photo', { exact: true });

test.beforeAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    allow(phone);
    await phone.launchApp(APP);
  }
});
test.beforeEach(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
  }
});

/** A line that both see, to look for what comes below it. */
async function line(from: Phone, to: Phone, name: string) {
  await send(from, `${name} ${tag}`);
  await expect(text(to, `${name} ${tag}`)).toBeVisible();
  await from.screen.keyboard.hide();
  return `${name} ${tag}`;
}

async function sendPhoto(phone: Phone, name: string) {
  pushFixture(phone, 'photo.png', `/sdcard/Pictures/${name}`);
  await phone.screen.getByLabel('Attach photo or file').tap();
  await text(phone, 'Photo').first().tap();
  await sendNewestPhoto(phone, name);
}

async function holdPhoto(phone: Phone) {
  await expect.poll(async () => {
    if (!(await phone.screen.getByLabel('Reply to message').isVisible())) await photos(phone).last().longPress();
    return phone.screen.getByLabel('Reply to message').isVisible();
  }, { timeout: 15_000 }).toBe(true);
}

test('a photo in a channel reaches the others, and can be answered, forwarded and deleted', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  const before = await line(alice, bob, 'Photo below');
  await sendPhoto(alice, `haydn-channel-${tag}.png`);
  await arrivesBelow(alice, photos(alice), before);
  await arrivesBelow(bob, photos(bob), before);
  await expect(text(bob, 'Retry photo')).toHaveCount(0);

  await holdPhoto(bob);
  await bob.screen.getByLabel('Reply to message').tap();
  await send(bob, `Nice ${tag}`);
  await expect(text(alice, /· Photo$/).last()).toBeVisible();
  await bob.screen.keyboard.hide();

  await holdPhoto(bob);
  await tapAction(bob, 'Forward message');
  await text(bob, 'Alice').last().tap();
  await text(bob, 'Forward').last().tap();
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await expect(photos(alice).last()).toBeVisible({ timeout: 40_000 });

  await openTab(alice, 'Spaces');
  await openChannel(alice, 'general');
  await holdPhoto(alice);
  await tapAction(alice, 'Delete message');
  await text(alice, 'Delete').last().tap();
  await expect(text(bob, 'Message deleted').last()).toBeVisible({ timeout: 30_000 });
});

test('a file in a channel can be saved', async ({ phones: { alice, bob } }) => {
  const notes = `haydn-channel-${tag}.txt`;
  pushFixture(alice, 'notes.txt', `/sdcard/Download/${notes}`);
  await alice.screen.getByLabel('Attach photo or file').tap();
  await openFiles(alice);
  await text(alice, notes).first().tap();
  await expect(text(alice, 'To #general')).toBeVisible();
  await text(alice, 'Send').last().tap();
  await expect(text(bob, notes).last()).toBeVisible();
  expect(await offers(alice, notes, 'Edit message')).toBe(false);
  adb(bob, 'shell', `rm -f '/sdcard/Download/${notes}'`);
  await openActions(bob, notes);
  await tapAction(bob, 'Save file');
  await text(bob, /^save$/i).tap();
  await expect(bob.screen.getByLabel('Show channels or swipe right')).toBeVisible();
  await expect.poll(() => adb(bob, 'shell', `cat '/sdcard/Download/${notes}' 2>/dev/null || true`), { timeout: 20_000 }).toContain('Haydn two-phone test file');
});

test('a voice note in a channel can be recorded and played', async ({ phones: { alice, bob } }) => {
  const before = await line(alice, bob, 'Voice below');
  await alice.screen.getByLabel('Record a voice note').tap();
  // The test tool can't always read a screen that changes all the time.
  await expect.poll(() => text(alice, /^Recording · ([5-9]|\d\d)s/).isVisible().catch(() => false), { timeout: 60_000 }).toBe(true);
  await alice.screen.getByLabel('Send voice note').tap();
  await arrivesBelow(bob, bob.screen.getByLabel('Play voice note'), before);
  await bob.screen.getByLabel('Play voice note').last().tap();
  await expect(bob.screen.getByLabel('Pause voice note')).toBeVisible();
  // Leaving the channel stops it.
  await bob.screen.getByLabel('Show channels or swipe right').tap();
  await openTab(bob, 'Chats');
  await openTab(bob, 'Spaces');
  await openChannel(bob, 'general');
  await expect(bob.screen.getByLabel('Play voice note').last()).toBeVisible();
});

test('a GIF from the server can be sent to a channel', async ({ phones: { alice, bob } }) => {
  const before = await line(alice, bob, 'GIF below');
  await alice.screen.getByLabel('GIFs').tap();
  await text(alice, 'Trending').first().tap();
  await expect(alice.screen.getByLabel('Favorite GIF').nth(1)).toBeVisible();
  // Without a preview there is nothing to tap yet.
  await expect(alice.screen.getByLabel('Loading GIF')).toHaveCount(0, { timeout: 20_000 });
  // The star is in the corner of its GIF. The titles are different on every server.
  const star = (await alice.screen.getByLabel('Favorite GIF').first().boundingBox())!;
  await alice.screen.tap(star.x - 20, star.y + star.height + 20);
  await arrivesBelow(bob, bob.screen.getByLabel('Animated GIF'), before);
});

test('a photo chosen without a network waits and is sent later', async ({ phones: { alice, bob } }) => {
  const before = await line(alice, bob, 'Offline below');
  setOffline(alice, true);
  try {
    await sendPhoto(alice, `haydn-offline-${tag}.png`);
    await arrivesBelow(alice, photos(alice), before);
    await expect(text(alice, 'Sending…').last()).toBeVisible();
    // It is still there after the app was closed.
    adb(alice, 'shell', `am force-stop ${APP}`);
    await alice.launchApp(APP);
    await openTab(alice, 'Spaces');
    await openChannel(alice, 'general');
    await expect(text(alice, 'Sending…').last()).toBeVisible();
  } finally {
    setOffline(alice, false);
  }
  await arrivesBelow(bob, photos(bob), before, 60_000);
});

test('a photo in a private vault shows there too', async ({ phones: { alice, bob } }) => {
  await openChannel(alice, 'core-vault');
  await openChannel(bob, 'core-vault');
  // Somebody who left the Space and came back decides again.
  await expect(text(bob, /^(Private vault · Encrypted|Use this group)$/).first()).toBeVisible();
  if (await text(bob, 'Use this group').isVisible()) await text(bob, 'Use this group').tap();
  const before = await line(alice, bob, 'Vault photo');
  await sendPhoto(alice, `haydn-vault-${tag}.png`);
  await arrivesBelow(bob, photos(bob), before);
  await arrivesBelow(alice, photos(alice), before);
});
