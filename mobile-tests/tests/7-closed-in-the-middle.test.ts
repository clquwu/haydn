import { createHash, randomBytes } from 'node:crypto';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { addressServer } from './support/address-server';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, openChat, openFiles, pushFile, text } from './support/haydn';
import { open } from './support/quilibrium';

// Needs the chat between Alice and Bob from 1-chat.test.ts. Takes about 20 minutes, because the app asks again after 15.
const tag = Date.now().toString(36).slice(-5);
const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
const MB = 1024 * 1024;
const PORT = 3491;
let address: Awaited<ReturnType<typeof addressServer>>;
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const said = (phone: Phone, what: RegExp) => [...adb(phone, 'logcat', '-d', '-s', 'HaydnLarge:*').matchAll(what)];

test.beforeAll(async ({ phones: { alice, bob } }) => {
  // Without it, emulators don't find each other.
  address = await addressServer(PORT);
  for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} sh -c 'echo 10.0.2.2:${PORT} > files/address-servers'`);
});
test.afterAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} rm -f files/address-servers; rm -f /sdcard/Download/closed-*`);
  await address.stop();
  rmSync(folder, { recursive: true, force: true });
});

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

test('a file of 56 MB goes on by itself after the app was closed in the middle', async ({ phones: { alice, bob } }) => {
  test.setTimeout(26 * 60_000);
  for (const phone of [alice, bob]) open(phone);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  const name = `closed-${tag}.bin`;
  const hash = await sendFile(alice, name, 56 * MB);
  const offered = text(bob, /^56\.0 MB · Tap to get it$/);
  await expect(offered).toBeVisible({ timeout: 90_000 });
  adb(bob, 'logcat', '-c');
  await offered.tap();
  const began = Date.now();
  await expect.poll(() => said(bob, /kept \d+ of/g).length, { timeout: 90_000, intervals: [50] }).toBeGreaterThan(Number(process.env.HAYDN_CLOSE_AFTER ?? 2));
  adb(bob, 'shell', `am force-stop ${APP}`);
  const before = said(bob, /kept \d+ of/g).length;
  const pieces = Number(said(bob, /kept \d+ of (\d+)/g)[0][1]);
  console.log(`closed after ${before} of ${pieces} pieces`);
  expect(before).toBeLessThan(pieces);

  await wait(5);
  adb(bob, 'logcat', '-c');
  open(bob);
  await openChat(bob, 'Alice');
  // From here on nobody touches either phone.
  await wait(60);
  const early = said(bob, /asks the other phone/g).length;
  if (early) console.log(`Bob:\n${adb(bob, 'logcat', '-d', '-s', 'HaydnLarge:*')}\nAlice:\n${adb(alice, 'logcat', '-d', '-s', 'HaydnLarge:*')}`);
  // If the app was closed before it had saved that it read the offer, it reads the offer once more and tries that first. The
  // other phone was there a moment ago, so it then asks once. Anything else has to wait for 15 minutes.
  const readAgain = said(bob, /begins with \d+ of/g).length > 0;
  expect(early, readAgain ? 'once after the old offer' : 'not more than once in 15 minutes').toBeLessThanOrEqual(readAgain ? 1 : 0);
  await expect.poll(() => said(bob, /kept \d+ of/g).length, { timeout: 20 * 60_000, intervals: [10_000] }).toBe(pieces - before);
  console.log(`went on ${Math.round((Date.now() - began) / 60_000)} minutes after it was tapped`);
  expect(said(bob, /asks the other phone with (\d+)/g)[0][1]).toBe(String(before));
  await expect(text(bob, /^56\.0 MB · Tap to save$/)).toBeVisible({ timeout: 60_000 });
  await isSaved(bob, name, /^56\.0 MB · Tap to save$/, hash);
});
