import { createHash, randomBytes } from 'node:crypto';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { addressServer } from './support/address-server';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, openChat, openFiles, openTab, pushFile, settingsRow, text } from './support/haydn';
import { open } from './support/quilibrium';

// Needs the chat between Alice and Bob from 1-chat.test.ts. Somebody begins to hide their IP address while a large file goes straight from phone to phone.
const tag = Date.now().toString(36).slice(-5);
const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
const MB = 1024 * 1024;
const PORT = 3491;
let address: Awaited<ReturnType<typeof addressServer>>;
const HIDE = 'Hide my IP address from contacts';
const said = (phone: Phone, what: RegExp) => [...adb(phone, 'logcat', '-d', '-s', 'HaydnLarge:*').matchAll(what)];

test.beforeAll(async ({ phones: { alice, bob } }) => {
  // Without it, emulators don't find each other.
  address = await addressServer(PORT);
  for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} sh -c 'echo 10.0.2.2:${PORT} > files/address-servers'`);
});
test.afterAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} rm -f files/address-servers; rm -f /sdcard/Download/hide-*`);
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

const last = (phone: Phone, what: RegExp) => Number(said(phone, what).at(-1)?.[1] ?? NaN);

/** Everything after the switch comes through a server, with the pieces that were there already. */
async function goesOnThroughAServer(bob: Phone, name: string, mb: number, hash: string, tappedAt: number) {
  await expect.poll(() => said(bob, /asks for pieces through a server/g).length, { timeout: 60_000, intervals: [200] }).toBeGreaterThan(0);
  console.log(`${mb} MB: through a server ${Math.round((Date.now() - tappedAt) / 100) / 10} s after the switch, with ${last(bob, /begins with (\d+) of/g)} of ${last(bob, /begins with \d+ of (\d+)/g)} pieces`);
  expect(last(bob, /begins with (\d+) of/g)).toBeGreaterThan(0);
  expect(last(bob, /begins with (\d+) of/g)).toBeLessThan(last(bob, /begins with \d+ of (\d+)/g));
  const saved = new RegExp(`^${mb}\\.0 MB · Tap to save$`);
  await expect(text(bob, saved)).toBeVisible({ timeout: 6 * 60_000 });
  // Only the first try was direct.
  expect(said(bob, /asks for pieces directly/g)).toHaveLength(1);
  await isSaved(bob, name, saved, hash);
}

const shownAgain = async (phone: Phone, other: string) => {
  await (await settingsRow(phone, HIDE)).tap();
  await openTab(phone, 'Chats');
  await openChat(phone, other);
};

test('a file goes on through a server when the person who sends it begins to hide their address', async ({ phones: { alice, bob } }) => {
  test.setTimeout(12 * 60_000);
  for (const phone of [alice, bob]) open(phone);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  const name = `hide-${tag}-a.bin`;
  const hash = await sendFile(alice, name, 56 * MB);
  await expect(text(bob, /^56\.0 MB · Tap to get it$/)).toBeVisible({ timeout: 90_000 });
  const row = await settingsRow(alice, HIDE);
  adb(bob, 'logcat', '-c');
  await text(bob, /^56\.0 MB · Tap to get it$/).tap();
  await expect.poll(() => said(bob, /kept \d+ of/g).length, { timeout: 90_000, intervals: [50] }).toBeGreaterThan(1);
  const tappedAt = Date.now();
  await row.tap();
  try {
    await goesOnThroughAServer(bob, name, 56, hash, tappedAt);
  } finally {
    await shownAgain(alice, 'Bob');
  }
});

test('and when the person who gets it does', async ({ phones: { alice, bob } }) => {
  test.setTimeout(14 * 60_000);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  // Finding the switch takes a moment, so this one is larger.
  const name = `hide-${tag}-b.bin`;
  const hash = await sendFile(alice, name, 130 * MB);
  await expect(text(bob, /^130\.0 MB · Tap to get it$/)).toBeVisible({ timeout: 120_000 });
  adb(bob, 'logcat', '-c');
  await text(bob, /^130\.0 MB · Tap to get it$/).tap();
  const row = await settingsRow(bob, HIDE);
  expect(said(bob, /kept \d+ of/g).length).toBeGreaterThan(0);
  const tappedAt = Date.now();
  await row.tap();
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  try {
    await goesOnThroughAServer(bob, name, 130, hash, tappedAt);
  } finally {
    await shownAgain(bob, 'Alice');
  }
});
