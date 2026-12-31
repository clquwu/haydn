import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { APP, expect, type Phone } from './support/phones';
import { adb, createAccount, fill, openChat, openTab, pushFile, send, sendNewestPhoto, text } from './support/haydn';
import { filesOnServers, lose } from './support/lost';
import { noisyPng } from './support/noise';
import { open } from './support/quilibrium';
import { befriend, startOver, test } from './support/three';

startOver();
const said = (phone: Phone, what: string) => adb(phone, 'logcat', '-d', '-s', 'HaydnLarge:*').split(what).length - 1;

test('two members miss the same photo, and it is sent again once for both', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(600_000);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  await befriend(alice, carol, 'Carol');
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), 'Three of us');
  await alice.screen.keyboard.hide();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Carol').last().tap();
  await text(alice, 'Create group').last().tap();
  for (const phone of [bob, carol]) await text(phone, 'Three of us').first().tap();
  await send(alice, 'Before the photo');
  for (const phone of [bob, carol]) await expect(text(phone, 'Before the photo')).toBeVisible({ timeout: 60_000 });

  for (const phone of [bob, carol]) adb(phone, 'shell', `am force-stop ${APP}`);
  for (const phone of [alice, bob, carol]) adb(phone, 'logcat', '-c');
  const before = new Set(filesOnServers().flat());
  const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
  writeFileSync(join(folder, 'lost-group.png'), noisyPng(1600, 1200));
  pushFile(alice, join(folder, 'lost-group.png'), '/sdcard/Pictures/lost-group.png');
  rmSync(folder, { recursive: true });
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').first().tap();
  await sendNewestPhoto(alice, 'lost-group.png');
  await expect.poll(() => /sent part (\d+) of \1\b/.test(adb(alice, 'logcat', '-d', '-s', 'HaydnLarge:*')), { timeout: 90_000 }).toBe(true);
  await new Promise((done) => setTimeout(done, 5_000));
  lose([...new Set(filesOnServers().flat())].filter((name) => !before.has(name)));

  for (const phone of [bob, carol]) open(phone);
  for (const phone of [bob, carol]) await openChat(phone, 'Three of us');
  for (const phone of [bob, carol]) await expect(phone.screen.getByLabel('Photo', { exact: true })).toBeVisible({ timeout: 240_000 });
  expect(said(alice, 'sent a lost file again')).toBe(1);
  // Usually one. Both only if their letters crossed.
  const asked = said(bob, 'asked for a lost file') + said(carol, 'asked for a lost file');
  console.log(`asked ${asked} times`);
  expect(asked).toBeGreaterThanOrEqual(1);
  expect(asked).toBeLessThanOrEqual(2);
});
