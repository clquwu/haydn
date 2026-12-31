import { createHash, randomBytes } from 'node:crypto';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, arrivesBelow, openActions, openChat, openFiles, pushFile, send, sendNewestPhoto, tapAction, text } from './support/haydn';
import { filesOnServers, lose } from './support/lost';
import { noisyPng } from './support/noise';
import { open } from './support/quilibrium';

// Needs the chat between Alice and Bob from 1-chat.test.ts, and the local servers.
test.skip(!!process.env.HAYDN_RELAY_URL && !process.env.HAYDN_LOCAL_HTTPS, 'Only files on the local servers can be deleted.');
const tag = Date.now().toString(36).slice(-5);
const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
const stop = (phone: Phone) => adb(phone, 'shell', `am force-stop ${APP}`);
const said = (phone: Phone, what: string) => adb(phone, 'logcat', '-d', '-s', 'HaydnLarge:*').split(what).length - 1;
const allSent = (phone: Phone) => {
  const sent = [...adb(phone, 'logcat', '-d', '-s', 'HaydnLarge:*').matchAll(/sent part (\d+) of (\d+)/g)];
  return sent.length > 0 && sent.at(-1)![1] === sent.at(-1)![2];
};

test.afterAll(({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) adb(phone, 'shell', 'rm -f /sdcard/Download/lost-* /sdcard/Pictures/lost-*');
  rmSync(folder, { recursive: true, force: true });
});
test.beforeEach(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) open(phone);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  for (const phone of [alice, bob]) adb(phone, 'logcat', '-c');
});

/** [work] sends something. Then both servers lose it, and both phones are off. */
async function sentAndLost(alice: Phone, bob: Phone, work: () => Promise<void>) {
  stop(bob);
  const before = new Set(filesOnServers().flat());
  await work();
  await expect.poll(() => allSent(alice), { timeout: 90_000 }).toBe(true);
  await new Promise((done) => setTimeout(done, 5_000));
  const names = [...new Set(filesOnServers().flat())].filter((name) => !before.has(name));
  stop(alice);
  expect(names.length).toBeGreaterThan(0);
  lose(names);
  return { names };
}

test('a photo that the servers lost comes again by itself, as soon as the one who sent it is there', async ({ phones: { alice, bob } }) => {
  test.setTimeout(360_000);
  await send(alice, `Lost photo ${tag}`);
  await expect(text(bob, `Lost photo ${tag}`)).toBeVisible({ timeout: 30_000 });
  const name = `lost-${tag}.png`;
  writeFileSync(join(folder, name), noisyPng(1600, 1200));
  const { names } = await sentAndLost(alice, bob, async () => {
    pushFile(alice, join(folder, name), `/sdcard/Pictures/${name}`);
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Attach photo or file').tap();
    await text(alice, 'Photo').first().tap();
    await sendNewestPhoto(alice, name);
  });
  open(bob);
  await openChat(bob, 'Alice');
  await expect(text(bob, 'Getting this photo again…')).toBeVisible({ timeout: 90_000 });
  await expect.poll(() => said(bob, 'asked for a lost file'), { timeout: 30_000 }).toBe(1);
  // Another look doesn't ask again.
  stop(bob);
  open(bob);
  await openChat(bob, 'Alice');
  await expect(text(bob, 'Getting this photo again…')).toBeVisible({ timeout: 60_000 });
  expect(said(bob, 'asked for a lost file')).toBe(1);

  open(alice);
  await expect.poll(() => said(alice, 'sent a lost file again'), { timeout: 120_000 }).toBe(1);
  await arrivesBelow(bob, bob.screen.getByLabel('Photo', { exact: true }), `Lost photo ${tag}`, 90_000);
  await expect(text(bob, 'Getting this photo again…')).toHaveCount(0);
  // The same encrypted parts. This chat has only one server, see 9-lost-file-two-servers for another one.
  const now = filesOnServers().map((all) => all.filter((one) => names.includes(one)));
  expect([...new Set(now.flat())].sort()).toEqual([...names].sort());
});

test('a file that the servers lost can be saved once it is there again', async ({ phones: { alice, bob } }) => {
  test.setTimeout(360_000);
  const name = `lost-${tag}.bin`;
  const content = randomBytes(3 * 1024 * 1024);
  writeFileSync(join(folder, name), content);
  await sentAndLost(alice, bob, async () => {
    pushFile(alice, join(folder, name), `/sdcard/Download/${name}`);
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Attach photo or file').tap();
    await openFiles(alice);
    await text(alice, name).first().tap();
    await text(alice, 'Send').tap();
  });
  open(bob);
  await openChat(bob, 'Alice');
  const save = async () => {
    await openActions(bob, name);
    await tapAction(bob, 'Save file');
    const button = text(bob, /^save$/i);
    if (await button.isVisible({ timeout: 10_000 }).catch(() => false)) await button.tap();
  };
  await save();
  await expect.poll(() => said(bob, 'asked for a lost file'), { timeout: 60_000 }).toBe(1);
  open(alice);
  await expect.poll(() => said(alice, 'sent a lost file again'), { timeout: 120_000 }).toBe(1);
  await new Promise((done) => setTimeout(done, 10_000));
  open(bob);
  await openChat(bob, 'Alice');
  await save();
  const hash = createHash('sha256').update(content).digest('hex');
  // Android calls the second one "(1)" if an empty one is left.
  await expect.poll(() => adb(bob, 'shell', `sha256sum /sdcard/Download/lost-${tag}* 2>/dev/null || true`), { timeout: 60_000 }).toContain(hash);
});
