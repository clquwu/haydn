import { createHash, randomBytes } from 'node:crypto';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { addressServer } from './support/address-server';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, openChat, openFiles, pushFile, sendNewestPhoto, setOffline, text } from './support/haydn';
import { noisyPng } from './support/noise';
import { open } from './support/quilibrium';

// Needs the chat between Alice and Bob from 1-chat.test.ts. Both phones are there all the time, so files could go straight
// from one to the other. On mobile data, larger ones have to wait until somebody opens them.
const tag = Date.now().toString(36).slice(-5);
const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
const MB = 1024 * 1024;
const PORT = 3491;
let address: Awaited<ReturnType<typeof addressServer>>;
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

/** On mobile data, or what Android takes for it. */
function metered(phone: Phone, on: boolean) {
  const name = adb(phone, 'shell', 'dumpsys wifi').match(/SSID: "([^"]+)"/)?.[1] ?? 'AndroidWifi';
  // It answers with an error although it works.
  adb(phone, 'shell', `cmd netpolicy set metered-network ${name} ${on} || true`);
  expect(adb(phone, 'shell', 'cmd netpolicy list wifi-networks')).toContain(`${name};${on}`);
}

const log = (phone: Phone, about: 'HaydnDirect' | 'HaydnLarge') => adb(phone, 'logcat', '-d', '-s', `${about}:*`).toString();
const count = (phone: Phone, what: RegExp) => [...log(phone, 'HaydnLarge').matchAll(what)].length;
const expectNoError = async (phone: Phone) => {
  await expect(text(phone, /^(Retry|Not sent|Couldn’t send|Could not send)/i)).toHaveCount(0);
};

test.beforeAll(async ({ phones: { alice, bob } }) => {
  // Without it, emulators don't find each other.
  address = await addressServer(PORT);
  for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} sh -c 'echo 10.0.2.2:${PORT} > files/address-servers'`);
});
test.beforeEach(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) open(phone);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  for (const phone of [alice, bob]) adb(phone, 'logcat', '-c');
});
test.afterAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    setOffline(phone, false);
    metered(phone, false);
    adb(phone, 'shell', `run-as ${APP} rm -f files/address-servers`);
    adb(phone, 'shell', 'rm -f /sdcard/Download/mobile-* /sdcard/Pictures/mobile-*');
  }
  await address.stop();
  rmSync(folder, { recursive: true, force: true });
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

const isSaved = async (phone: Phone, name: string, label: RegExp, hash: string) => {
  await text(phone, label).last().tap();
  await text(phone, /^save$/i).tap();
  await expect.poll(() => adb(phone, 'shell', `sha256sum '/sdcard/Download/${name}' 2>/dev/null || true`).split(' ')[0], { timeout: 60_000 }).toBe(hash);
};

test('with both phones on mobile data, a small photo comes at once and a large one waits for a tap', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  for (const phone of [alice, bob]) metered(phone, true);
  try {
    await sendPhoto(alice, `mobile-${tag}-a.png`, 700, 500);
    await expect.poll(() => /received \d+ bytes/.test(log(bob, 'HaydnDirect')), { timeout: 60_000 }).toBe(true);
    expect(log(alice, 'HaydnDirect')).toMatch(/sent \d+ bytes/);
    await expect(bob.screen.getByLabel('Loading photo')).toHaveCount(0, { timeout: 30_000 });
    await expect(text(bob, 'Tap to load in full')).toHaveCount(0);

    for (const phone of [alice, bob]) adb(phone, 'logcat', '-c');
    await sendPhoto(alice, `mobile-${tag}-b.png`, 2400, 1800);
    await expect.poll(() => log(alice, 'HaydnDirect'), { timeout: 60_000 }).toContain('goes over the servers');
    await expect(text(bob, 'Tap to load in full').last()).toBeVisible({ timeout: 90_000 });
    await wait(3);
    expect(log(bob, 'HaydnDirect')).not.toContain('received');
    expect(count(bob, /got part \d+ of/g), 'only the beginning, from the servers').toBe(1);
    await expectNoError(alice);
    // The one who sent it isn't needed any more.
    adb(alice, 'shell', `am force-stop ${APP}`);
    await text(bob, 'Tap to load in full').last().tap();
    await expect(bob.screen.getByLabel('Photo from Alice')).toBeVisible({ timeout: 30_000 });
    await expect(bob.screen.getByLabel('Loading photo')).toHaveCount(0, { timeout: 60_000 });
    await bob.screen.getByLabel('Close photo').tap();
    await expect(text(bob, 'Tap to load in full')).toHaveCount(0);
  } finally {
    for (const phone of [alice, bob]) metered(phone, false);
  }
});

test('a file of 20 MB waits on the servers, and comes with a tap on mobile data', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  for (const phone of [alice, bob]) metered(phone, true);
  try {
    const name = `mobile-${tag}-c.bin`;
    const hash = await sendFile(alice, name, 20 * MB);
    const waits = text(bob, /^20\.0 MB · Tap to get it$/);
    await expect(waits).toBeVisible({ timeout: 90_000 });
    await expect.poll(() => count(alice, /on \d+ servers/g), { timeout: 120_000 }).toBe(1);
    await wait(3);
    expect(count(bob, /(kept|got part|begins with) \d+/g), 'nothing of it came, and no connection was tried').toBe(0);
    await expectNoError(alice);
    adb(alice, 'shell', `am force-stop ${APP}`);
    await waits.tap();
    await expect(text(bob, /^20\.0 MB · Tap to save$/)).toBeVisible({ timeout: 120_000 });
    await isSaved(bob, name, /^20\.0 MB · Tap to save$/, hash);
  } finally {
    for (const phone of [alice, bob]) metered(phone, false);
  }
});

test('a file stops when Wi-Fi ends, and goes on by itself when it is back', async ({ phones: { alice, bob } }) => {
  test.setTimeout(420_000);
  const name = `mobile-${tag}-d.bin`;
  try {
    const hash = await sendFile(alice, name, 48 * MB);
    await expect.poll(() => count(bob, /kept \d+ of/g), { timeout: 90_000, intervals: [50] }).toBeGreaterThan(2);
    metered(bob, true);
    const atOnce = count(bob, /kept \d+ of/g);
    // One part may already be on its way.
    await wait(15);
    const before = count(bob, /kept \d+ of/g);
    const linesBefore = count(bob, /(kept|got part) \d+/g);
    console.log(`stopped after ${before} parts, ${atOnce} when mobile data began`);
    expect(before, 'only the part that was on its way').toBeLessThanOrEqual(atOnce + 1);
    expect(before).toBeLessThan(49);
    await expect(text(bob, /^48\.0 MB · Tap to get it$/)).toBeVisible({ timeout: 30_000 });
    await expect.poll(() => count(alice, /on \d+ servers/g), { timeout: 180_000 }).toBe(1);
    await wait(5);
    const after = count(bob, /(kept|got part) \d+/g);
    if (after !== linesBefore) console.log(adb(bob, 'logcat', '-d', '-v', 'time', '-s', 'HaydnLarge:*', 'HaydnDirect:*').toString());
    expect(after, 'nothing more came').toBe(linesBefore);
    await expectNoError(alice);

    metered(bob, false);
    // Like a phone that comes home.
    setOffline(bob, true);
    await wait(3);
    setOffline(bob, false);
    await expect(text(bob, /^48\.0 MB · Tap to save$/)).toBeVisible({ timeout: 240_000 });
    expect(count(bob, /got part \d+ of/g), 'only the rest').toBeLessThanOrEqual(53 - before);
    await isSaved(bob, name, /^48\.0 MB · Tap to save$/, hash);
  } finally {
    metered(bob, false);
  }
});
