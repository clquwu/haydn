import { execFileSync } from 'node:child_process';
import { APP, expect, serial, test, type Phone } from './support/phones';
import { adb, openChannel, openChat, openTab, pushFixture, rowInSheet, send, tapNewestPhoto, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts.
const tag = Date.now().toString(36).slice(-4);
test.describe.configure({ mode: 'serial' });

/** How much of the space left of [name] has the colors of photo.png, which has the same blue everywhere. */
async function showsPhoto(phone: Phone, name: ReturnType<typeof text>) {
  const box = (await name.boundingBox())!;
  const raw = execFileSync('adb', ['-s', serial(phone), 'exec-out', 'screencap'], { maxBuffer: 64 * 1024 * 1024, timeout: 20_000 });
  const width = raw.readUInt32LE(0);
  const dp = Number(adb(phone, 'shell', 'wm density').match(/(\d+)\s*$/)![1]) / 160;
  let [alike, all] = [0, 0];
  for (let y = Math.round(box.y); y < box.y + 24 * dp; y += 3) {
    for (let x = Math.max(0, Math.round(box.x - 50 * dp)); x < box.x - 14 * dp; x += 3) {
      const [r, g, b] = raw.subarray(16 + (y * width + x) * 4);
      all++;
      if (Math.abs(b - 140) < 20 && Math.abs(r - b) + Math.abs(g - b) > 40) alike++;
    }
  }
  return alike / all;
}

const expectPhoto = (phone: Phone, name: () => ReturnType<typeof text>, there: boolean) => {
  const poll = expect.poll(() => showsPhoto(phone, name()), { timeout: 45_000 });
  return there ? poll.toBeGreaterThan(0.25) : poll.toBeLessThan(0.05);
};

async function openPictures(phone: Phone) {
  await openTab(phone, 'You');
  await text(phone, 'Profile picture').first().tap();
  await expect(text(phone, /Everybody you chat with gets it/)).toBeVisible();
}

async function choose(phone: Phone) {
  pushFixture(phone, 'photo.png', '/sdcard/Pictures/haydn-me.png');
  await openPictures(phone);
  await text(phone, /^(Choose a|Change) picture$/).tap();
  await tapNewestPhoto(phone, 'haydn-me.png');
  await expect(text(phone, 'Picture saved.')).toBeVisible();
  await phone.screen.getByLabel('Close settings').tap();
}

test('a contact sees my picture, also after a restart, until I remove it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  const title = () => text(bob, 'Alice').first();
  // One may be left from an earlier run.
  await openPictures(alice);
  if (await text(alice, 'Remove picture').isVisible()) {
    await text(alice, 'Remove picture').tap();
    await expect(text(alice, 'Picture removed.')).toBeVisible();
  }
  await alice.screen.getByLabel('Close settings').tap();
  await expectPhoto(bob, title, false);
  await choose(alice);
  await expectPhoto(bob, title, true);
  await expect(text(bob, /is now called/)).not.toBeVisible();
  adb(bob, 'shell', 'am', 'force-stop', APP);
  await bob.launchApp(APP);
  await openChat(bob, 'Alice');
  await expectPhoto(bob, title, true);

  await openPictures(alice);
  await text(alice, 'Remove picture').tap();
  await expect(text(alice, 'Picture removed.')).toBeVisible();
  await alice.screen.getByLabel('Close settings').tap();
  await expectPhoto(bob, title, false);
});

test('a Space only shows my picture if I want that', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await choose(alice);
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
  }
  // Somebody else in between, so that the next message shows who wrote it.
  await send(bob, `Hello ${tag}`);
  await send(alice, `Here I am ${tag}`);
  await expect(text(bob, `Here I am ${tag}`)).toBeVisible();
  const author = () => text(bob, 'Alice').last();
  await expectPhoto(bob, author, false);

  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Space info and members').tap();
  await (await rowInSheet(alice, 'Show my profile picture here')).tap();
  // The sheet stays open while it saves.
  const close = alice.screen.getByLabel('Close Space info');
  await expect.poll(async () => { if (await close.isVisible()) await close.tap(); return close.isVisible(); }, { timeout: 30_000 }).toBe(false);
  // Android 15 doesn't tell the test tool about switches. Her own messages show it too, once it is saved.
  await expectPhoto(alice, () => text(alice, 'Alice').last(), true);
  // Bob's phone asks again when he opens the Space.
  adb(bob, 'shell', 'am', 'force-stop', APP);
  await bob.launchApp(APP);
  await openTab(bob, 'Spaces');
  await openChannel(bob, 'general');
  await expectPhoto(bob, author, true);
});
