import { createHash, randomBytes } from 'node:crypto';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, openChat, openFiles, pushFile, send, sendNewestPhoto, setOffline, text } from './support/haydn';
import { noisyPng } from './support/noise';
import { open } from './support/quilibrium';

// Needs the chat between Alice and Bob from 1-chat.test.ts. The phone that gets something is off while it is sent, so that it
// goes over the servers and not straight from phone to phone.
const tag = Date.now().toString(36).slice(-5);
const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
const MB = 1024 * 1024;
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

/** On mobile data, or what Android takes for it. */
function metered(phone: Phone, on: boolean) {
  const name = adb(phone, 'shell', 'dumpsys wifi').match(/SSID: "([^"]+)"/)?.[1] ?? 'AndroidWifi';
  // It answers with an error although it works.
  adb(phone, 'shell', `cmd netpolicy set metered-network ${name} ${on} || true`);
  expect(adb(phone, 'shell', 'cmd netpolicy list wifi-networks')).toContain(`${name};${on}`);
}

/** The numbers of the parts that were [sent or got], in order. */
const parts = (phone: Phone, what: 'sent' | 'got') =>
  [...adb(phone, 'logcat', '-d', '-s', 'HaydnLarge:*').matchAll(new RegExp(`${what} part (\\d+) of (\\d+)`, 'g'))].map((m) => ({ part: Number(m[1]), of: Number(m[2]) }));
const stop = (phone: Phone) => adb(phone, 'shell', `am force-stop ${APP}`);

test.afterAll(({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    setOffline(phone, false);
    metered(phone, false);
    adb(phone, 'shell', 'rm -f /sdcard/Download/parts-* /sdcard/Pictures/parts-* /sdcard/Movies/parts-*');
  }
  rmSync(folder, { recursive: true, force: true });
});
test.beforeEach(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) open(phone);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  for (const phone of [alice, bob]) adb(phone, 'logcat', '-c');
});

async function sendPhoto(phone: Phone, name: string, width: number, height: number) {
  writeFileSync(join(folder, name), noisyPng(width, height));
  pushFile(phone, join(folder, name), `/sdcard/Pictures/${name}`);
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Attach photo or file').tap();
  await text(phone, 'Photo').first().tap();
  await sendNewestPhoto(phone, name);
}

async function sendFile(phone: Phone, name: string, bytes: number) {
  writeFileSync(join(folder, name), randomBytes(bytes));
  pushFile(phone, join(folder, name), `/sdcard/Download/${name}`);
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Attach photo or file').tap();
  await openFiles(phone);
  await text(phone, name).first().tap();
  await text(phone, 'Send').tap();
  return createHash('sha256').update(readFileSync(join(folder, name))).digest('hex');
}

const allSent = (phone: Phone) => {
  const sent = parts(phone, 'sent');
  return sent.length > 0 && new Set(sent.map((one) => one.part)).size === sent[0].of;
};

/** No network for a while. */
async function breakOff(phone: Phone) {
  setOffline(phone, true);
  await wait(8);
  setOffline(phone, false);
}

/** After a break, only what was on its way comes twice. */
function expectNotTwice(phone: Phone, what: 'sent' | 'got') {
  const all = parts(phone, what);
  const twice = all.length - new Set(all.map((one) => one.part)).size;
  console.log(`${what} ${all.length} parts of ${all[0].of}, ${twice} of them twice`);
  expect(twice).toBeLessThanOrEqual(3);
}

// The small one has less than 1 MB.
for (const [size, letter, width, height] of [['large', 'a', 2400, 1800], ['small', 'd', 600, 500]] as const) test(`on mobile data only the beginning of a ${size} photo comes by itself, and all of it when somebody opens it`, async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  stop(bob);
  metered(bob, true);
  try {
    await sendPhoto(alice, `parts-${tag}-${letter}.png`, width, height);
    await expect.poll(() => allSent(alice), { timeout: 90_000 }).toBe(true);
    if (size === 'small') expect(parts(alice, 'sent')[0].of).toBe(2);
    else expect(parts(alice, 'sent')[0].of).toBeGreaterThan(2);
    adb(bob, 'logcat', '-c');
    open(bob);
    await openChat(bob, 'Alice');
    await expect(text(bob, 'Tap to load in full').last()).toBeVisible({ timeout: 60_000 });
    await wait(3);
    expect(parts(bob, 'got').map((one) => one.part)).toEqual([1]);
    // The photo itself, because others can be above it.
    await text(bob, 'Tap to load in full').last().tap();
    await expect(bob.screen.getByLabel('Photo from Alice')).toBeVisible({ timeout: 30_000 });
    await expect(bob.screen.getByLabel('Loading photo')).toHaveCount(0, { timeout: 60_000 });
    const got = parts(bob, 'got');
    expect(got.map((one) => one.part).sort((a, b) => a - b)).toEqual(Array.from({ length: got[0].of }, (_, i) => i + 1));
    await bob.screen.getByLabel('Close photo').tap();
    await expect(text(bob, 'Tap to load in full')).toHaveCount(0);
  } finally {
    metered(bob, false);
  }
});

test('on Wi-Fi a photo comes by itself, also when the connection breaks on the way', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  stop(bob);
  await send(alice, `Large photo ${tag}`);
  await sendPhoto(alice, `parts-${tag}-b.png`, 4000, 3000);
  await expect.poll(() => allSent(alice), { timeout: 90_000 }).toBe(true);
  adb(bob, 'logcat', '-c');
  open(bob);
  await openChat(bob, 'Alice');
  await expect.poll(() => parts(bob, 'got').length, { timeout: 60_000, intervals: [100] }).toBeGreaterThan(0);
  await breakOff(bob);
  await expect.poll(async () => {
    const retry = text(bob, 'Retry photo');
    if (await retry.isVisible()) await retry.tap();
    const got = parts(bob, 'got');
    return new Set(got.map((one) => one.part)).size === got[0].of;
  }, { timeout: 90_000 }).toBe(true);
  expectNotTwice(bob, 'got');
  await expect(bob.screen.getByLabel('Loading photo')).toHaveCount(0, { timeout: 30_000 });
});

test('a file goes on where it stopped, for the one who sends it and the one who gets it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(480_000);
  const name = `parts-${tag}-c.bin`;
  stop(bob);
  const hash = await sendFile(alice, name, 45 * MB);
  await expect.poll(() => parts(alice, 'sent').length, { timeout: 90_000, intervals: [100] }).toBeGreaterThan(4);
  await breakOff(alice);
  await expect.poll(() => allSent(alice), { timeout: 240_000 }).toBe(true);
  expectNotTwice(alice, 'sent');
  await wait(3);
  stop(alice);
  open(bob);
  await openChat(bob, 'Alice');
  const line = (what: string) => text(bob, new RegExp(`45\\.0 MB · ${what}`)).first();
  await expect(line('Tap to get it')).toBeVisible({ timeout: 90_000 });
  adb(bob, 'logcat', '-c');
  await line('Tap to get it').tap();
  await expect.poll(() => parts(bob, 'got').length, { timeout: 90_000, intervals: [100] }).toBeGreaterThan(4);
  await breakOff(bob);
  await expect(line('Tap to save')).toBeVisible({ timeout: 240_000 });
  expectNotTwice(bob, 'got');
  await line('Tap to save').tap();
  await text(bob, /^save$/i).tap();
  await expect.poll(() => adb(bob, 'shell', `sha256sum '/sdcard/Download/${name}' 2>/dev/null || true`).split(' ')[0], { timeout: 60_000 }).toBe(hash);
});

test('a video goes on where it stopped, for the one who sends it and the one who gets it, and plays', async ({ phones: { alice, bob } }) => {
  // The folder of 5-videos.test.ts. phone.mp4 has 24.9 MB and 12 seconds.
  test.skip(!process.env.HAYDN_VIDEOS, 'needs videos');
  test.setTimeout(480_000);
  stop(bob);
  pushFile(alice, join(process.env.HAYDN_VIDEOS!, 'phone.mp4'), `/sdcard/Movies/parts-${tag}.mp4`);
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').first().tap();
  await text(alice, /^Video.* taken on/).first().tap();
  const add = text(alice, /^(Add|Done)( \(\d+\))?$/);
  await expect(text(alice, 'Original quality').or(add).first()).toBeVisible();
  if (await add.isVisible()) await add.tap();
  await text(alice, 'Original quality').tap();
  await alice.screen.getByLabel('Send message').tap();
  const place = text(alice, 'Send without its location?');
  if (await place.isVisible({ timeout: 2_000 }).catch(() => false)) await text(alice, 'Send').last().tap();
  await expect.poll(() => parts(alice, 'sent').length, { timeout: 120_000, intervals: [100] }).toBeGreaterThan(4);
  await breakOff(alice);
  await expect.poll(() => allSent(alice), { timeout: 240_000 }).toBe(true);
  expectNotTwice(alice, 'sent');
  await wait(5);
  stop(alice);
  open(bob);
  await openChat(bob, 'Alice');
  const waits = text(bob, /^2\d\.\d MB · Tap to get it$/);
  await expect(waits).toBeVisible({ timeout: 90_000 });
  adb(bob, 'logcat', '-c');
  await waits.tap();
  await expect.poll(() => parts(bob, 'got').length, { timeout: 90_000, intervals: [100] }).toBeGreaterThan(4);
  await breakOff(bob);
  await expect.poll(() => { const got = parts(bob, 'got'); return new Set(got.map((one) => one.part)).size === got[0].of; }, { timeout: 240_000 }).toBe(true);
  expectNotTwice(bob, 'got');
  // The newest message, and no other video is in this chat.
  await bob.screen.getByLabel('Play video').last().tap();
  await expect(bob.screen.getByLabel('Pause video')).toBeVisible({ timeout: 20_000 });
  await wait(2);
  await bob.screen.getByLabel('Pause video').tap();
  await expect(bob.screen.getByLabel('Position in the video')).toBeVisible();
  await bob.screen.getByLabel('Close video').tap();
});
