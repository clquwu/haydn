import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, openChat, openFiles, openTab, pushFile, send, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-5);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
test.afterAll(() => rmSync(folder, { recursive: true, force: true }));

test.beforeEach(async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
});

async function pick(phone: Phone, name: string, content: Buffer | string) {
  writeFileSync(join(folder, name), content);
  pushFile(phone, join(folder, name), `/sdcard/Download/${name}`);
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Attach photo or file').tap();
  await openFiles(phone);
  await text(phone, name).first().tap();
}

test('an empty file is refused, and the chat goes on', async ({ phones: { alice, bob } }) => {
  await pick(alice, `empty-${tag}.txt`, '');
  // Android's own short notice says why. It isn't part of the screen that the test can read.
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
  adb(alice, 'shell', 'screencap -p /sdcard/notice.png');
  await wait(2);
  await expect(text(alice, 'Send file?')).not.toBeVisible();
  await send(alice, `After empty ${tag}`);
  await expect(text(bob, `After empty ${tag}`)).toBeVisible();
});

test('a damaged photo is not sent as it is', async ({ phones: { alice, bob } }) => {
  await pick(alice, `broken-${tag}.jpg`, Buffer.concat([Buffer.from([0xff, 0xd8, 0xff, 0xe0]), Buffer.from('not a picture at all')]));
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
  await wait(2);
  await expect(text(alice, /^Send (photo|file|without)/)).not.toBeVisible();
  await expect(alice.screen.getByLabel('Photo 1 of 1')).not.toBeVisible();
  await send(alice, `After broken ${tag}`);
  await expect(text(bob, `After broken ${tag}`)).toBeVisible();
  await expect(text(bob, `broken-${tag}.jpg`)).not.toBeVisible();
  expect(adb(alice, 'shell', `pidof ${APP}`).trim()).not.toBe('');
});

test('a file with a very long name, in another script, arrives with its name', async ({ phones: { alice, bob } }) => {
  const name = `${tag}-${'résumé-Ünïcödé-文書-'.repeat(5)}end.txt`;
  await pick(alice, name, 'long name');
  await expect(text(alice, 'Send file?')).toBeVisible();
  await text(alice, 'Send').tap();
  await expect(text(bob, new RegExp(`^${tag}-résumé`)).last()).toBeVisible({ timeout: 30_000 });
});

test('cancelling sends nothing, and “Don’t show this again” sends the next file right away', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await pick(alice, `no-${tag}.txt`, 'no');
  await expect(text(alice, 'Send file?')).toBeVisible();
  await text(alice, 'Cancel').tap();
  await expect(text(alice, 'Send file?')).not.toBeVisible();
  await send(alice, `After cancel ${tag}`);
  await expect(text(bob, `After cancel ${tag}`)).toBeVisible();
  await expect(text(bob, `no-${tag}.txt`)).not.toBeVisible();

  await pick(alice, `yes-${tag}.txt`, 'yes');
  await text(alice, 'Don’t show this again').tap();
  await text(alice, 'Send').tap();
  await expect(text(bob, `yes-${tag}.txt`).last()).toBeVisible({ timeout: 30_000 });
  await pick(alice, `next-${tag}.txt`, 'next');
  await expect(text(bob, `next-${tag}.txt`).last()).toBeVisible({ timeout: 30_000 });
  await expect(text(alice, 'Send file?')).not.toBeVisible();

  // It can be turned on again.
  await openTab(alice, 'You');
  const again = text(alice, 'Ask again before sending files').first();
  for (let i = 0; i < 6 && !(await again.isVisible()); i++) await alice.screen.swipe('up');
  await again.tap();
  await openChat(alice, 'Bob');
  await pick(alice, `asked-${tag}.txt`, 'asked');
  await expect(text(alice, 'Send file?')).toBeVisible();
  await text(alice, 'Cancel').tap();
});
