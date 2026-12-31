import { execFileSync } from 'node:child_process';
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { APP, expect, serial, test, type Phone } from './support/phones';
import { adb, arrivesBelow, openChannel, openChat, openTab, pushFile, send, sendNewestPhoto, text } from './support/haydn';
import { noisyPng } from './support/noise';

// Needs the chat from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts, which Alice owns and Bob has joined.
const tag = Date.now().toString(36).slice(-4);
const folder = mkdtempSync(join(tmpdir(), 'haydn-view-'));
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const photos = (phone: Phone) => phone.screen.getByLabel('Photo', { exact: true });
const close = (phone: Phone) => phone.screen.getByLabel('Close photo');

test.beforeAll(async ({ phones: { alice, bob } }) => { for (const phone of [alice, bob]) await phone.launchApp(APP); });
test.afterAll(({ phones: { alice } }) => {
  rmSync(folder, { recursive: true, force: true });
  adb(alice, 'shell', 'rm -f /sdcard/Pictures/view-*');
});

async function sendPhoto(from: Phone, to: Phone, line: string, fixture?: string) {
  await send(from, line);
  await expect(text(to, line)).toBeVisible();
  const name = `view-${Date.now().toString(36)}.${fixture ? 'jpg' : 'png'}`;
  // Wider than high, so that a whole photo leaves the upper part of an upright screen black.
  writeFileSync(join(folder, name), fixture ? readFileSync(join(__dirname, 'fixtures', fixture)) : noisyPng(1200, 900));
  pushFile(from, join(folder, name), `/sdcard/Pictures/${name}`);
  await from.screen.keyboard.hide();
  await to.screen.keyboard.hide();
  await from.screen.getByLabel('Attach photo or file').tap();
  await text(from, 'Photo').first().tap();
  await sendNewestPhoto(from, name);
  await arrivesBelow(to, photos(to), line, 60_000);
}

/** The one that came last is the lowest on the screen. */
async function tapNewest(phone: Phone) {
  // The list still moves for a moment.
  await wait(1);
  const boxes = await Promise.all(Array.from({ length: await photos(phone).count() }, (_, i) => photos(phone).nth(i).boundingBox().catch(() => null)));
  const box = boxes.filter((one) => one !== null).sort((a, b) => b.y - a.y)[0]!;
  await phone.screen.tap(box.x + box.width / 2, box.y + Math.min(box.height, 200) / 2);
}

/** How many of a row of points in the upper part of the screen aren't black. */
function pointsAbove(phone: Phone) {
  const raw = execFileSync('adb', ['-s', serial(phone), 'exec-out', 'screencap'], { maxBuffer: 64 * 1024 * 1024 });
  const [width, height] = [raw.readUInt32LE(0), raw.readUInt32LE(4)];
  const start = raw.length - width * height * 4;
  let lit = 0;
  for (let i = 1; i < 20; i++) {
    const at = start + (Math.floor(height / 4) * width + Math.floor(width * i / 20)) * 4;
    if (raw[at] + raw[at + 1] + raw[at + 2] > 60) lit++;
  }
  return lit;
}

async function doubleTap(phone: Phone, photo: string) {
  const box = (await phone.screen.getByLabel(photo).boundingBox())!;
  // The two taps of the test tool are too far apart. Both commands here take equally long to start.
  const tap = `input tap ${Math.round(box.x + box.width / 2)} ${Math.round(box.y + box.height / 2)}`;
  adb(phone, 'shell', `${tap} & sleep 0.15; ${tap}; wait`);
}

function shot(phone: Phone, name: string) {
  if (process.env.HAYDN_SHOTS) writeFileSync(join(process.env.HAYDN_SHOTS, `photo-${name}.png`), execFileSync('adb', ['-s', serial(phone), 'exec-out', 'screencap', '-p'], { maxBuffer: 64 * 1024 * 1024 }));
}

test('a photo in a chat fills the screen, gets larger with a double tap, and closes', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await sendPhoto(alice, bob, `To look at ${tag}`);
  await tapNewest(bob);
  await expect(bob.screen.getByLabel('Photo from Alice')).toBeVisible({ timeout: 30_000 });
  await wait(1);
  shot(bob, 'whole');
  expect(pointsAbove(bob)).toBe(0);
  await expect.poll(async () => {
    if (pointsAbove(bob) < 10) await doubleTap(bob, 'Photo from Alice');
    await wait(1.5);
    return pointsAbove(bob);
  }, { timeout: 30_000 }).toBeGreaterThan(10);
  shot(bob, 'zoomed');
  // Moved to its edge, it is still on the screen.
  for (let i = 0; i < 3; i++) await bob.screen.swipe('left');
  expect(pointsAbove(bob)).toBeGreaterThan(10);
  await expect(bob.screen.getByLabel('Photo from Alice')).toBeVisible();
  await expect.poll(async () => {
    if (pointsAbove(bob) > 0) await doubleTap(bob, 'Photo from Alice');
    await wait(1.5);
    return pointsAbove(bob);
  }, { timeout: 30_000 }).toBe(0);
  await close(bob).tap();
  await expect(close(bob)).not.toBeVisible();
  await expect(text(bob, `To look at ${tag}`)).toBeVisible();

  // Also with the back button, and for the one who sent it.
  await tapNewest(alice);
  await expect(alice.screen.getByLabel('Photo from you')).toBeVisible({ timeout: 30_000 });
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(close(alice)).not.toBeVisible();
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
  // Holding it still opens the bar of the message.
  await expect.poll(async () => {
    if (!(await alice.screen.getByLabel('Reply to message').isVisible())) await photos(alice).first().longPress();
    return alice.screen.getByLabel('Reply to message').isVisible();
  }, { timeout: 15_000 }).toBe(true);
  await expect(close(alice)).not.toBeVisible();
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
});

test('a photo in a channel opens too, and one that its server lost says so', async ({ phones: { alice, bob } }) => {
  test.skip(!!process.env.HAYDN_HUB_URL && !process.env.HAYDN_LOCAL_HTTPS, 'Only files on the local servers can be deleted.');
  test.setTimeout(240_000);
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
  }
  const all = () => ['space', 'space2'].flatMap((hub) => {
    const spaces = join(__dirname, `../.run/${hub}-data/spaces`);
    return (existsSync(spaces) ? readdirSync(spaces) : []).map((id) => join(spaces, id, 'channels/general/files')).filter(existsSync)
      .flatMap((files) => readdirSync(files).map((file) => join(files, file)));
  });
  await sendPhoto(alice, bob, `In a channel ${tag}`);
  await tapNewest(bob);
  await expect(photos(bob).last()).toBeVisible();
  await expect(close(bob)).toBeVisible();
  await expect(bob.screen.getByLabel('Loading photo')).not.toBeVisible({ timeout: 30_000 });
  await expect(text(bob, /no longer available|Can’t reach/)).not.toBeVisible();
  shot(bob, 'channel');
  await close(bob).tap();
  // The text beside a photo doesn't open it.
  await text(bob, `In a channel ${tag}`).tap();
  await expect(close(bob)).not.toBeVisible();

  // Bob's phone is off, or it would have the whole photo already.
  const before = new Set(all());
  adb(bob, 'shell', `am force-stop ${APP}`);
  await send(alice, `Soon lost ${tag}`);
  const name = `view-${Date.now().toString(36)}.jpg`;
  pushFile(alice, join(__dirname, 'fixtures', 'camera.jpg'), `/sdcard/Pictures/${name}`);
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').first().tap();
  await sendNewestPhoto(alice, name);
  const added = () => all().filter((file) => !before.has(file));
  await expect.poll(() => added().length, { timeout: 60_000 }).toBeGreaterThan(0);
  await wait(5);
  for (const file of added()) rmSync(file);
  await bob.launchApp(APP);
  await openTab(bob, 'Spaces');
  await openChannel(bob, 'general');
  await expect(text(bob, 'This photo is no longer available').last()).toBeVisible({ timeout: 60_000 });
  shot(bob, 'lost');
  await expect(text(bob, `Soon lost ${tag}`)).toBeVisible();
});
