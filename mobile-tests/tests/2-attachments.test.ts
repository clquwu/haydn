import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { expect, test, type Phone } from './support/phones';
import { adb, arrivesBelow, openActions, openChat, openFiles, openTab, pushFile, pushFixture, send, sendNewestPhoto, text } from './support/haydn';

// A new name each time, because the file picker puts new files first.
const tag = Date.now().toString(36).slice(-4);
const notes = `haydn-notes-${tag}.txt`;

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

  await send(alice, `Photo next ${tag}`);
  await expect(text(bob, `Photo next ${tag}`)).toBeVisible();
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await sendNewestPhoto(alice);
  // It doesn't say where it was taken, so nothing is asked.
  await arrivesBelow(bob, bob.screen.getByLabel('Photo', { exact: true }), `Photo next ${tag}`);

  // The keyboard can come back with the chat, and a tap would miss the button while it moves.
  await alice.screen.keyboard.hide();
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
    await sendNewestPhoto(alice, `haydn-${from}`);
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

test('a photo that says where it was taken is asked about, until that is turned off', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
  const photos = bob.screen.getByLabel('Photo', { exact: true });
  const asked = text(alice, 'Send without its location?');
  /** From the files, because the photo picker already hands photos over without their place. */
  const pick = async (n: number) => {
    const name = `place${n}-${tag}.jpg`;
    writeFileSync(join(folder, name), withPlace(readFileSync(join(__dirname, 'fixtures/camera.jpg'))));
    pushFile(alice, join(folder, name), `/sdcard/Download/${name}`);
    rmSync(join(folder, name));
    await send(alice, `Place ${n} ${tag}`);
    await expect(text(bob, `Place ${n} ${tag}`)).toBeVisible();
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Attach photo or file').tap();
    await openFiles(alice);
    await text(alice, name).first().tap();
    // It waits above the text field until it is sent.
    await alice.screen.getByLabel('Send message').tap();
  };
  // Left from an earlier run, they would be the newest photos of another test.
  adb(alice, 'shell', 'rm -f /sdcard/Download/place*.jpg');
  await pick(1);
  // Android 12 sometimes empties the place in what its files hand over. Then there is nothing to ask.
  if (/^3[12]$/.test(adb(alice, 'shell', 'getprop ro.build.version.sdk').trim())) {
    await expect.poll(async () => await asked.isVisible() || await text(alice, /^(Read|Sent)/).last().isVisible()).toBe(true);
    await new Promise((done) => setTimeout(done, 3_000));
    if (!(await asked.isVisible())) return arrivesBelow(bob, photos, `Place 1 ${tag}`);
  }
  await expect(asked).toBeVisible();
  await text(alice, 'Don’t show this again').tap();
  await text(alice, 'Send').last().tap();
  await arrivesBelow(bob, photos, `Place 1 ${tag}`);
  await pick(2);
  await arrivesBelow(bob, photos, `Place 2 ${tag}`);
  await openTab(alice, 'You');
  const again = text(alice, 'Ask again before sending files');
  for (let i = 0; i < 5 && !(await again.isVisible()); i++) await alice.screen.swipe('up');
  await again.tap();
  await expect(again).not.toBeVisible();
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
  await openChat(alice, 'Bob');
  await pick(3);
  await expect(asked).toBeVisible();
  await text(alice, 'Cancel').tap();
  await alice.screen.getByLabel('Remove photo 1').tap();
});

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

/** The photo with 48.85° N, 2.35° E in its hidden details. */
function withPlace(photo: Buffer): Buffer {
  const tiff = Buffer.alloc(140);
  tiff.write('II*\0', 0, 'latin1');
  tiff.writeUInt32LE(8, 4);
  const entry = (at: number, tag: number, type: number, count: number, value: number) => {
    tiff.writeUInt16LE(tag, at); tiff.writeUInt16LE(type, at + 2); tiff.writeUInt32LE(count, at + 4); tiff.writeUInt32LE(value, at + 8);
  };
  tiff.writeUInt16LE(1, 8);
  entry(10, 0x8825, 4, 1, 26);
  tiff.writeUInt16LE(4, 26);
  entry(28, 1, 2, 2, 0x4e); entry(40, 2, 5, 3, 80); entry(52, 3, 2, 2, 0x45); entry(64, 4, 5, 3, 104);
  [48, 1, 51, 1, 0, 1, 2, 1, 21, 1, 0, 1].forEach((n, i) => tiff.writeUInt32LE(n, 80 + i * 4));
  const exif = Buffer.concat([Buffer.from('Exif\0\0', 'latin1'), tiff]);
  const head = Buffer.from([0xff, 0xe1, 0, 0]);
  head.writeUInt16BE(exif.length + 2, 2);
  return Buffer.concat([photo.subarray(0, 2), head, exif, photo.subarray(2)]);
}
