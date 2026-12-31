import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, createAccount, inviteLink, openChat, pushFile, send, sendNewestPhoto, startOver, text } from './support/haydn';
import { address, localServers } from './support/local-servers';
import { noisyPng } from './support/noise';
import { open } from './support/quilibrium';

// The chat is on two servers. A photo is only on one of them, and when that one loses it, the new copy goes to the other.
const ONE = 8797;
const TWO = 8798;
const { start, stop, allow, ask, stopAll } = localServers('lost');
const count = (question: string) => [ONE, TWO].map((port) => Number(ask(port, question)));
const said = (phone: Phone, what: string) => adb(phone, 'logcat', '-d', '-s', 'HaydnLarge:*').split(what).length - 1;

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(async ({ phones: { alice, bob } }) => {
  await start(ONE, TWO);
  await start(TWO, ONE);
  for (const phone of [alice, bob]) for (const port of [ONE, TWO]) allow(phone, port);
});
test.afterAll(({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) adb(phone, 'shell', 'rm -f /sdcard/Pictures/lost-two.png');
});
test.afterAll(stopAll);

test('the new copy of a lost photo goes to the other server', async ({ phones: { alice, bob } }) => {
  test.setTimeout(480_000);
  const both = `${address(ONE)}, ${address(TWO)}`;
  await createAccount(alice, 'Alice', undefined, both);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, both);
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  const since = Date.now();
  await expect(text(bob, 'Alice').first()).toBeVisible({ timeout: 120_000 });
  console.log(`the chat was set up after ${Math.round((Date.now() - since) / 1000)} s`);
  await openChat(bob, 'Alice');
  await expect.poll(() => count('SELECT COUNT(*) FROM mirrors').join(' '), { timeout: 60_000 }).toBe('1 1');
  // Bob hears about the second server inside the chat. Whatever comes after that shows that he knows.
  await new Promise((done) => setTimeout(done, 3_000));
  await openChat(alice, 'Bob');
  await send(alice, 'Now on two');
  await expect(text(bob, 'Now on two')).toBeVisible();

  adb(bob, 'shell', `am force-stop ${APP}`);
  for (const phone of [alice, bob]) adb(phone, 'logcat', '-c');
  const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
  writeFileSync(join(folder, 'lost-two.png'), noisyPng(1600, 1200));
  pushFile(alice, join(folder, 'lost-two.png'), '/sdcard/Pictures/lost-two.png');
  rmSync(folder, { recursive: true });
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').first().tap();
  await sendNewestPhoto(alice, 'lost-two.png');
  await expect.poll(() => /sent part (\d+) of \1\b/.test(adb(alice, 'logcat', '-d', '-s', 'HaydnLarge:*')), { timeout: 90_000 }).toBe(true);
  await new Promise((done) => setTimeout(done, 5_000));
  adb(alice, 'shell', `am force-stop ${APP}`);
  const had = count('SELECT COUNT(*) FROM files');
  expect(had.filter((files) => files > 0)).toHaveLength(1);
  const [lostBy, other] = had[0] > 0 ? [ONE, TWO] : [TWO, ONE];
  await stop(lostBy);
  ask(lostBy, 'DELETE FROM files');
  await start(lostBy, other);

  open(bob);
  await openChat(bob, 'Alice');
  await expect(text(bob, 'Getting this photo again…')).toBeVisible({ timeout: 90_000 });
  open(alice);
  await expect.poll(() => said(alice, 'sent a lost file again'), { timeout: 120_000 }).toBe(1);
  await expect(bob.screen.getByLabel('Photo', { exact: true })).toBeVisible({ timeout: 90_000 });
  await expect(text(bob, 'Getting this photo again…')).toHaveCount(0);
  expect(count('SELECT COUNT(*) FROM files')).toEqual(had.toReversed());
});
