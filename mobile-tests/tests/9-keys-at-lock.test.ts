import { execFileSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { addressServer } from './support/address-server';
import { talks } from './support/calls';
import { APP, expect, serial, test, type Phone } from './support/phones';
import { adb, lock, lockedCallButton, notifications, openChat, openClub, openFiles, openTab, pushFile, send, servers, text, unlock } from './support/haydn';

/*
 * A locked phone forgets its opened keys at once, and closes accounts that nobody used for 5 minutes. Everything that goes on while
 * it is locked has to go on after that too. Not on Android 12 to 14, where nothing is forgotten. Needs the chat from
 * 1-chat.test.ts, the Space from 4-groups-spaces.test.ts and `turnserver`. HAYDN_LOCKED_MINUTES: how long (7).
 */
test.describe.configure({ mode: 'serial' });
const tag = Date.now().toString(36).slice(-4);
const MINUTES = Number(process.env.HAYDN_LOCKED_MINUTES ?? 7);
const MB = 1024 * 1024;
const PORT = 3491;
let address: Awaited<ReturnType<typeof addressServer>>;
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const open = (phone: Phone) => adb(phone, 'shell', `am start -n ${APP}/.MainActivity`);
const speed = (phone: Phone, kbits: number | 'full') => execFileSync('adb', ['-s', serial(phone), 'emu', 'network', 'speed', `${kbits}`]);
const folder = mkdtempSync(join(tmpdir(), 'haydn-lock-'));
const crashes = (phone: Phone) => adb(phone, 'shell', 'logcat -d -s AndroidRuntime:E').split('\n').filter((line) => line.includes('FATAL')).length;

test.beforeAll(async ({ phones: { alice, bob } }) => {
  address = await addressServer(PORT);
  for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} sh -c 'echo 10.0.2.2:${PORT} > files/address-servers'`);
});
test.beforeEach(({ phones: { alice, bob } }) => { for (const phone of [alice, bob]) open(phone); });
test.afterAll(async ({ phones: { alice, bob } }) => {
  servers('resume', 'space');
  for (const phone of [alice, bob]) {
    speed(phone, 'full');
    adb(phone, 'shell', `run-as ${APP} rm -f files/address-servers; rm -f /sdcard/Download/locked-*`);
    await unlock(phone);
  }
  await address?.stop();
  rmSync(folder, { recursive: true, force: true });
});

/** Waits that long, and looks now and then whether everything still goes on. */
async function locked(minutes: number, check = async () => {}) {
  for (let i = 0; i < minutes * 2; i++) { await wait(30); await check(); }
}

test('after minutes on a locked phone, messages, calls and posts still come in', async ({ phones: { alice, bob } }) => {
  test.setTimeout((MINUTES + 8) * 60_000);
  // Bob wants to hear of every post.
  await openClub(bob);
  await bob.screen.keyboard.hide();
  await bob.screen.getByLabel('Space info and members').tap();
  await text(bob, 'Alerts').scrollIntoViewIfNeeded();
  await text(bob, 'Alerts').tap();
  await text(bob, 'All posts').last().scrollIntoViewIfNeeded();
  await text(bob, 'All posts').last().tap();
  await wait(1);
  adb(bob, 'shell', 'input keyevent KEYCODE_BACK');
  await openTab(bob, 'Chats');
  await openClub(alice);
  lock(bob);
  try {
    await locked(MINUTES);
    let began = Date.now();
    await send(alice, `Post one ${tag}`);
    await expect.poll(() => notifications(bob), { timeout: 45_000 }).toContain('in a Space');
    console.log(`LOCKED ${MINUTES} min: a post alerted after ${Date.now() - began} ms`);
    await openTab(alice, 'Chats');
    await openChat(alice, 'Bob');
    began = Date.now();
    await send(alice, `Message ${tag}`);
    await expect.poll(() => notifications(bob), { timeout: 45_000 }).toContain('You may have new messages');
    console.log(`LOCKED: a message alerted after ${Date.now() - began} ms`);
    await alice.screen.keyboard.hide();
    began = Date.now();
    await alice.screen.getByLabel('Audio call').tap();
    await expect.poll(() => notifications(bob), { timeout: 30_000 }).toMatch(/Incoming (audio )?call/);
    console.log(`LOCKED: a call rang after ${Date.now() - began} ms`);
    await lockedCallButton(bob, /answer/i);
    adb(bob, 'shell', 'sleep 2; input text 1234; sleep 1; input keyevent KEYCODE_ENTER');
    for (const phone of [alice, bob]) await talks(phone);
    await alice.screen.getByLabel('End call').tap();
    await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
  } finally {
    await unlock(bob);
  }
  open(bob);
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await expect(text(bob, `Message ${tag}`)).toHaveCount(1);
  // The answer is read, so both directions work with the keys opened again.
  await send(bob, `Got it ${tag}`);
  await expect(text(alice, `Got it ${tag}`)).toBeVisible();
  await expect(text(bob, /^Read (· )?\d/).last()).toBeVisible();
  await openClub(bob);
  await expect(text(bob, `Post one ${tag}`)).toBeVisible();
});

test('a Space still alerts after its server started again meanwhile', async ({ phones: { alice, bob } }) => {
  test.setTimeout((MINUTES + 6) * 60_000);
  await openTab(bob, 'Chats');
  await openClub(alice);
  lock(bob);
  try {
    await locked(MINUTES);
    servers('servers');
    await wait(20);
    await send(alice, `Post two ${tag}`);
    await expect.poll(() => notifications(bob), { timeout: 120_000 }).toContain('in a Space');
  } finally {
    await unlock(bob);
  }
  open(bob);
  await openClub(bob);
  await expect(text(bob, `Post two ${tag}`)).toBeVisible();
});

test('a call that began before goes on, and ends when the other one hangs up', async ({ phones: { alice, bob } }) => {
  test.setTimeout((MINUTES + 5) * 60_000);
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Audio call').tap();
  await bob.screen.getByLabel('Answer with audio').tap({ timeout: 45_000 });
  for (const phone of [alice, bob]) await talks(phone);
  lock(bob);
  try {
    await locked(MINUTES, () => talks(alice));
    expect(notifications(bob)).toContain('Call in progress');
    await alice.screen.getByLabel('End call').tap();
    await expect.poll(() => notifications(bob), { timeout: 30_000 }).not.toContain('Call in progress');
  } finally {
    await unlock(bob);
  }
});

test('a voice channel goes on too, and can be left afterwards', async ({ phones: { alice, bob } }) => {
  test.setTimeout((MINUTES + 5) * 60_000);
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    const channels = phone.screen.getByLabel('Show channels or swipe right');
    if (await channels.isVisible()) await channels.tap();
    await text(phone, 'town-hall').first().tap();
    await expect(text(phone, 'Voice connected')).toBeVisible();
  }
  for (const phone of [alice, bob]) await expect(text(phone, /1 peer/)).toBeVisible({ timeout: 45_000 });
  lock(bob);
  try {
    await locked(MINUTES, () => expect(text(alice, /1 peer/)).toBeVisible());
  } finally {
    await unlock(bob);
  }
  open(bob);
  await expect(text(bob, /1 peer/)).toBeVisible({ timeout: 30_000 });
  await bob.screen.getByLabel('Leave voice channel').tap();
  await expect(text(alice, /1 peer/)).not.toBeVisible({ timeout: 45_000 });
  await alice.screen.getByLabel('Leave voice channel').tap();
});

for (const mb of [45, 110]) {
  test(`a file of ${mb} MB arrives while both phones are locked`, async ({ phones: { alice, bob } }) => {
    test.setTimeout(30 * 60_000);
    await openTab(bob, 'Chats');
    await openChat(bob, 'Alice');
    await openTab(alice, 'Chats');
    await openChat(alice, 'Bob');
    const name = `locked-${tag}-${mb}.bin`;
    const data = randomBytes(mb * MB);
    writeFileSync(join(folder, name), data);
    const hash = createHash('sha256').update(data).digest('hex');
    pushFile(alice, join(folder, name), `/sdcard/Download/${name}`);
    // So slow that it takes longer than the phones need to forget everything.
    for (const phone of [alice, bob]) speed(phone, Math.round((mb * 8 * 1024) / (MINUTES * 60)));
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Attach photo or file').tap();
    await openFiles(alice);
    await text(alice, name).first().tap();
    await text(alice, 'Send').tap();
    // Big ones only come when both agree.
    const says = (what: string) => new RegExp(`${mb}\\.0 MB · ${what}`);
    if (mb > 50) await text(bob, says('Tap to get it')).first().tap({ timeout: 90_000 });
    await wait(20);
    for (const phone of [alice, bob]) lock(phone);
    const began = Date.now();
    try {
      await locked(MINUTES + 1);
      for (const phone of [alice, bob]) speed(phone, 'full');
      await locked(1);
    } finally {
      for (const phone of [alice, bob]) await unlock(phone);
    }
    for (const phone of [alice, bob]) open(phone);
    await openChat(bob, 'Alice');
    const get = text(bob, says('Tap to get it')).first();
    if (await get.isVisible()) { console.log(`${mb} MB: had to be asked for again`); await get.tap(); }
    await expect(text(bob, says('Tap to save')).first()).toBeVisible({ timeout: 300_000 });
    console.log(`${mb} MB: there ${Math.round((Date.now() - began) / 1_000)} s after locking`);
    await text(bob, says('Tap to save')).first().tap();
    await text(bob, /^save$/i).tap();
    await expect.poll(() => adb(bob, 'shell', `sha256sum '/sdcard/Download/${name}' 2>/dev/null || true`).split(' ')[0], { timeout: 90_000 }).toBe(hash);
  });
}

test('locking twenty times quickly loses nothing', async ({ phones: { alice, bob } }) => {
  test.setTimeout(15 * 60_000);
  const before = [alice, bob].map(crashes);
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  for (let i = 1; i <= 20; i++) {
    await send(alice, `Quick ${i} ${tag}`);
    lock(bob);
    // Sometimes before it has forgotten its keys, sometimes in the middle of it, sometimes after.
    await wait((i % 4) * 0.7);
    await unlock(bob);
    if (i % 4 === 0) await send(bob, `Back ${i} ${tag}`);
  }
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await expect(text(bob, `Quick 20 ${tag}`)).toBeVisible({ timeout: 60_000 });
  const seen = new Set<string>();
  for (let i = 0; i < 12 && seen.size < 20; i++) {
    for (const [, n] of JSON.stringify(await bob.screen.viewTree()).matchAll(new RegExp(`Quick (\\d+) ${tag}`, 'g'))) seen.add(n);
    await bob.screen.swipe('down');
  }
  expect(seen.size).toBe(20);
  await expect(text(alice, `Back 20 ${tag}`)).toBeVisible();
  await expect(text(bob, 'Try again')).toHaveCount(0);
  expect([alice, bob].map(crashes)).toEqual(before);
});

test('how long it takes from unlocking until a message is sent', async ({ phones: { alice, bob } }) => {
  test.setTimeout((MINUTES + 4) * 60_000);
  await openTab(bob, 'Chats');
  lock(bob);
  await locked(MINUTES);
  await unlock(bob);
  open(bob);
  let began = Date.now();
  await openChat(bob, 'Alice');
  const opened = Date.now() - began;
  began = Date.now();
  await send(bob, `Awake ${tag}`);
  await openTab(alice, 'Chats');
  await expect(text(alice, `Awake ${tag}`).first()).toBeVisible({ timeout: 60_000 });
  console.log(`UNLOCKED: the chat was open after ${opened} ms, and its first message there ${Date.now() - began} ms later`);
});
