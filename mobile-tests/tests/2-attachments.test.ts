import { expect, test, type Phone } from './support/phones';
import { adb, openActions, openChat, openFiles, pushFixture, send, tapNewestPhoto, text } from './support/haydn';

// A new name each time, because the file picker puts new files first.
const notes = `haydn-notes-${Date.now().toString(36).slice(-4)}.txt`;

// Needs the chat between Alice and Bob from 1-chat.test.ts.
test.beforeEach(async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
});

test('reply and reaction reach the other phone', async ({ phones: { alice, bob } }) => {
  await send(alice, 'React to this');
  await openActions(bob, 'React to this');
  await text(bob, '👍').tap();
  await expect(text(alice, /👍/)).toBeVisible();
  await openActions(bob, 'React to this');
  await bob.screen.getByLabel('Reply to message').tap();
  await send(bob, 'Replying now');
  await expect(text(alice, 'Replying now')).toBeVisible();
  await expect(alice.screen.getByLabel('Replying to').last()).toBeVisible();
});

test('the newest message stays above the keyboard', async ({ phones: { alice } }) => {
  await alice.screen.keyboard.hide();
  await send(alice, 'Above the keyboard');
  expect(await alice.screen.keyboard.isVisible()).toBe(true);
  // The list is still scrolling right after sending.
  await expect.poll(async () => {
    const message = (await text(alice, 'Above the keyboard').boundingBox())!;
    const composer = (await alice.screen.getByLabel('Attach photo or file').boundingBox())!;
    return message.y + message.height - composer.y;
  }, { timeout: 5_000 }).toBeLessThanOrEqual(0);
  expect(await alice.screen.keyboard.isVisible()).toBe(true);
});

test('a photo and a file can be sent and saved', async ({ phones: { alice, bob } }) => {
  pushFixture(alice, 'photo.png', '/sdcard/Pictures/haydn-photo.png');
  pushFixture(alice, 'notes.txt', `/sdcard/Download/${notes}`);

  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await tapNewestPhoto(alice);
  await expect(text(alice, 'Send photo?')).toBeVisible();
  await text(alice, 'Send').tap();
  await expect(bob.screen.getByLabel('Photo', { exact: true }).last()).toBeVisible();

  await alice.screen.getByLabel('Attach photo or file').tap();
  await openFiles(alice);
  await text(alice, notes).first().tap();
  await expect(text(alice, 'Send file?')).toBeVisible();
  await text(alice, 'Send').tap();
  await expect(text(bob, notes).last()).toBeVisible();

  await openActions(bob, notes);
  await bob.screen.getByLabel('Save file').tap();
  await text(bob, /^save$/i).tap();
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
  await expect.poll(() => savedText(bob)).toContain('Haydn two-phone test file');
});

// camera.jpg is a motion photo as phones make them: saved sideways, with the camera's name and a video behind the picture.
for (const from of ['camera.jpg', 'camera.heic']) {
  test(`${from} arrives without its hidden details`, async ({ phones: { alice, bob } }) => {
    pushFixture(alice, from, `/sdcard/Pictures/haydn-${from}`);
    const photos = bob.screen.getByLabel('Photo', { exact: true });
    await send(alice, `Now ${from}`);
    await expect(text(bob, `Now ${from}`)).toBeVisible();
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Attach photo or file').tap();
    await text(alice, 'Photo').tap();
    await tapNewestPhoto(alice);
    await expect(text(alice, 'Send photo?')).toBeVisible();
    await text(alice, 'Send').tap();
    await expect.poll(async () => {
      const [photo, before] = [await photos.first().boundingBox(), await text(bob, `Now ${from}`).last().boundingBox()];
      return Boolean(photo && before && photo.y > before.y);
    }, { timeout: 20_000 }).toBe(true);
    await expect(alice.screen.getByLabel('Photo', { exact: true }).first()).toBeVisible();
    await expect(text(alice, 'Retry photo')).toHaveCount(0);

    await expect.poll(async () => {
      const save = bob.screen.getByLabel('Save file');
      if (!(await save.isVisible())) await photos.first().longPress();
      return save.isVisible();
    }, { timeout: 15_000 }).toBe(true);
    // The photo picker gives numbers instead of names.
    const newest = () => adb(bob, 'shell', 'ls -t /sdcard/Download | head -1').trim();
    const before = newest();
    await bob.screen.getByLabel('Save file').tap();
    await text(bob, /^save$/i).tap();
    await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
    await expect.poll(newest, { timeout: 20_000 }).not.toBe(before);
    const read = () => Buffer.from(adb(bob, 'shell', `base64 '/sdcard/Download/${newest()}'`), 'base64');
    await expect.poll(() => read().length, { timeout: 20_000 }).toBeGreaterThan(100_000);
    const photo = read().toString('latin1');
    expect(photo.slice(0, 2)).toBe('\xff\xd8');
    expect(photo).not.toMatch(/SecretCamera|SecretVideo|ftyp/);
    // Only how to turn it: 6 is a quarter to the right.
    if (from === 'camera.jpg') expect(photo).toContain('\xff\xe1\x00\x22Exif\0\0MM\x00\x2a\0\0\0\x08\0\x01\x01\x12\0\x03\0\0\0\x01\0\x06');
  });
}

test('a voice note can be recorded, played and sped up', async ({ phones: { alice, bob } }) => {
  await alice.screen.getByLabel('Record a voice note').tap();
  // Reading the screen of an older phone takes so long that a short one would be over.
  const long = process.env.HAYDN_PHONE_A ? /^Recording · [34]\ds/ : /^Recording · ([89]|\d\d)s/;
  await expect(text(alice, long)).toBeVisible({ timeout: 60_000 });
  await alice.screen.getByLabel('Send voice note').tap();
  await expect(bob.screen.getByLabel('Play voice note').last()).toBeVisible();
  await bob.screen.getByLabel('Play voice note').last().tap();
  await expect(bob.screen.getByLabel('Pause voice note')).toBeVisible();
  await bob.screen.getByLabel('Speed 1x').tap();
  await expect(bob.screen.getByLabel('Speed 1.5x')).toBeVisible();
  await bob.screen.getByLabel('Speed 1.5x').tap();
  await expect(bob.screen.getByLabel('Speed 2x')).toBeVisible();
});

const savedText = (phone: Phone) => adb(phone, 'shell', `cat /sdcard/Download/${notes} 2>/dev/null || true`);
