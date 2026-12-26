import { execFileSync } from 'node:child_process';
import { join } from 'node:path';
import { APP, expect, test } from './support/phones';
import { adb, inviteLink, openActions, openChat, openFiles, openTab, pushFixture, send, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts and the local server, whose database it changes.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const relay = (change: string) => execFileSync('sqlite3', [
  '-cmd', '.timeout 5000', join(__dirname, '../.run/relay-data/haydn_relay_meta.sqlite'), change,
], { encoding: 'utf8' }).trim();

test.skip(!!process.env.HAYDN_RELAY_URL, 'Only the local server can be changed.');

test.beforeEach(async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  for (const phone of [alice, bob]) await phone.screen.keyboard.hide();
});

test('an invite that expired is refused and named', async ({ phones: { alice, bob } }) => {
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  // An invite that nobody used yet is still shown.
  await text(alice, /^(Create one-time|New) invite$/).first().tap();
  const link = await inviteLink(alice);
  expect(Number(relay("UPDATE invites SET expires_at_ms = 1 WHERE updated_at_ms = (SELECT MAX(updated_at_ms) FROM invites); SELECT changes();"))).toBe(1);
  await bob.openUrl(link);
  await text(bob, /^Send (private )?request$/).tap();
  await expect(text(bob, /expired|no longer available/i).first()).toBeVisible();
  for (const phone of [alice, bob]) await openTab(phone, 'Chats');
});

test('a file that the server no longer has is not saved, and the chat goes on', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  const name = `gone-${tag}.txt`;
  pushFixture(alice, 'notes.txt', `/sdcard/Download/${name}`);
  await alice.screen.getByLabel('Attach photo or file').tap();
  await openFiles(alice);
  await text(alice, name).first().tap();
  await text(alice, 'Send').last().tap();
  await expect(text(bob, name).last()).toBeVisible();
  relay('UPDATE files SET expires_at_ms = 1');
  await openActions(bob, name);
  await bob.screen.getByLabel('Save file').tap();
  await text(bob, /^save$/i).tap();
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
  await wait(8);
  // No empty file is left behind either.
  expect(adb(bob, 'shell', 'ls /sdcard/Download')).not.toContain(name);
  await send(bob, `Without the file ${tag}`);
  await expect(text(alice, `Without the file ${tag}`)).toBeVisible();
  adb(alice, 'shell', `rm /sdcard/Download/${name}`);
});

test('messages go on when the phone changes between Wi-Fi and mobile data', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  try {
    for (const [round, wifi] of [false, true, false, true].entries()) {
      adb(bob, 'shell', `svc wifi ${wifi ? 'enable' : 'disable'}`);
      // Mobile data can take long to start on an emulator, which isn't what is tested here.
      await expect.poll(() => adb(bob, 'shell', 'echo | nc -w 1 10.0.2.2 8787 > /dev/null 2>&1 && echo yes || true').toString().trim(), { timeout: 60_000 }).toBe('yes');
      await send(alice, `To Bob ${round} ${tag}`);
      await expect(text(bob, `To Bob ${round} ${tag}`)).toHaveCount(1);
      await send(bob, `From Bob ${round} ${tag}`);
      await expect(text(alice, `From Bob ${round} ${tag}`)).toHaveCount(1);
    }
  } finally {
    adb(bob, 'shell', 'svc wifi enable');
  }
});

test('a call goes on when the phone changes to mobile data', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  const timer = /^\d\d:\d\d$/;
  await alice.screen.getByLabel('Audio call').tap();
  await bob.screen.getByLabel('Answer with audio').tap();
  for (const phone of [alice, bob]) await expect(text(phone, timer)).toBeVisible();
  try {
    adb(bob, 'shell', 'svc wifi disable');
    await wait(25);
    for (const phone of [alice, bob]) await expect(text(phone, timer)).toBeVisible();
  } finally {
    adb(bob, 'shell', 'svc wifi enable');
  }
  await wait(10);
  for (const phone of [alice, bob]) await expect(text(phone, timer)).toBeVisible();
  await alice.screen.getByLabel('End call').tap();
  for (const phone of [alice, bob]) await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible();
});

test('30 messages written without a network arrive once and in order', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  adb(alice, 'shell', 'cmd connectivity airplane-mode enable');
  try {
    for (let i = 1; i <= 30; i++) await send(alice, `Queue ${i} of 30 ${tag}`);
  } finally {
    adb(alice, 'shell', 'cmd connectivity airplane-mode disable');
  }
  await expect(text(bob, `Queue 30 of 30 ${tag}`)).toHaveCount(1, { timeout: 90_000 });
  const heights: number[] = [];
  for (const i of [28, 29, 30]) heights.push((await text(bob, `Queue ${i} of 30 ${tag}`).boundingBox())!.y);
  expect(heights).toEqual([...heights].sort((a, b) => a - b));
  // Nothing comes a second time after a restart.
  adb(bob, 'shell', `am force-stop ${APP}`);
  await bob.launchApp(APP);
  await openChat(bob, 'Alice');
  await expect(text(bob, `Queue 30 of 30 ${tag}`)).toHaveCount(1);
});
