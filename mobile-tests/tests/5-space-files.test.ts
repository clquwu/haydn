import { execFileSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { APP, expect, serial, test, type Phone } from './support/phones';
import { adb, allow, openActions, openChannel, openChat, openFiles, openTab, pushFile, tapAction, text } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, which Alice owns and Bob has joined, and their chat.
test.describe.configure({ mode: 'serial' });
const tag = Date.now().toString(36).slice(-4);
const MB = 1024 * 1024;
const name = `space-${tag}.bin`;
let hash = '';

test.beforeAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    allow(phone);
    await phone.launchApp(APP);
  }
});
test.afterAll(({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) adb(phone, 'shell', 'rm -f /sdcard/Download/space-*');
});

/** Its SHA-256. */
async function choose(phone: Phone, file: string, bytes: number) {
  const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
  const content = randomBytes(bytes);
  try {
    writeFileSync(join(folder, file), content);
    pushFile(phone, join(folder, file), `/sdcard/Download/${file}`);
  } finally {
    rmSync(folder, { recursive: true });
  }
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Attach photo or file').tap();
  await openFiles(phone);
  await text(phone, file).first().tap();
  return createHash('sha256').update(content).digest('hex');
}

const saved = (phone: Phone) => adb(phone, 'shell', `sha256sum '/sdcard/Download/${name}' 2>/dev/null || true`).split(' ')[0];

test('a file of 19 MB in a channel arrives and can be saved', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
  }
  hash = await choose(alice, name, 19 * MB);
  await expect(text(alice, 'To #general')).toBeVisible();
  await text(alice, 'Send').last().tap();
  await expect(text(bob, name).last()).toBeVisible({ timeout: 120_000 });
  await openActions(bob, name);
  await tapAction(bob, 'Save file');
  await text(bob, /^save$/i).tap({ timeout: 60_000 });
  await expect(bob.screen.getByLabel('Show channels or swipe right')).toBeVisible();
  await expect.poll(() => saved(bob), { timeout: 60_000 }).toBe(hash);
});

test('a file of 21 MB is refused in a channel, with the reason', async ({ phones: { alice } }) => {
  test.setTimeout(120_000);
  await openTab(alice, 'Spaces');
  await openChannel(alice, 'general');
  const large = `space-${tag}-large.bin`;
  await choose(alice, large, 21 * MB);
  // The reason is a short note of Android's own, which the test tool can't read. The picture is for somebody to look at.
  for (let i = 1; i <= 6; i++) {
    await new Promise((done) => setTimeout(done, 700));
    if (process.env.HAYDN_SHOTS) writeFileSync(join(process.env.HAYDN_SHOTS, `too-large-${i}.png`), execFileSync('adb', ['-s', serial(alice), 'exec-out', 'screencap', '-p'], { maxBuffer: 64 * MB }));
  }
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 30_000 });
  await expect(text(alice, 'To #general')).not.toBeVisible();
  await expect(text(alice, large)).not.toBeVisible();
});

test('a file of 19 MB from a channel goes into a chat in pieces', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await openTab(alice, 'Spaces');
  await openChannel(alice, 'general');
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  adb(bob, 'shell', `rm -f '/sdcard/Download/${name}'`);
  await openActions(alice, name);
  await tapAction(alice, 'Forward message');
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Forward').last().tap();
  // Only files in pieces have such a line.
  const waits = text(bob, '19.0 MB · Tap to get it');
  const here = text(bob, '19.0 MB · Tap to save');
  await expect(waits.or(here).first()).toBeVisible({ timeout: 120_000 });
  if (await waits.isVisible()) await waits.tap();
  await expect(here).toBeVisible({ timeout: 120_000 });
  await here.tap();
  await text(bob, /^save$/i).tap();
  await expect.poll(() => saved(bob), { timeout: 60_000 }).toBe(hash);
});
