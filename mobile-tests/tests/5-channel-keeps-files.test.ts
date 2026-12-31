import { spawn, type ChildProcess } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { crc32 } from 'node:zlib';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, allow, arrivesBelow, fill, joinSpace, notifications, openChannel, openFiles, openTab, pushFile, send, sendNewestPhoto, tapAction, tapAdd, tapInSheet, text } from './support/haydn';
import { noisyGif, noisyPng } from './support/noise';

// Needs the Space from 4-groups-spaces.test.ts, which Alice owns and Bob has joined, and their chat. The hub with little room is this test's own.
test.describe.configure({ mode: 'serial' });
const MB = 1024 * 1024;
const PORT = 8798;
const HUB = `http://10.0.2.2:${PORT}`;
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const folder = mkdtempSync(join(tmpdir(), 'haydn-keeps-'));
const data = join(folder, 'hub');
let hub: ChildProcess | undefined;
let id = '';

const HINTS = {
  Automatic: /^Until the Space is full\. /,
  '7 days': /^Older photos and files are deleted for everyone, /,
  Forever: /^Photos and files here never make room for new ones\. /,
};

/** Three quarters of its room are for files, and a tenth of these for GIFs. */
async function startHub(roomMb: number) {
  await stopHub();
  hub = spawn(join(process.env.HAYDN_BIN ?? join(__dirname, '../../../haydn-nodes/target/release'), 'haydn-space-node'),
    ['--listen', `127.0.0.1:${PORT}`, '--public-origin', HUB, '--data-dir', data, '--operator', 'Haydn-Test-small'],
    { stdio: 'ignore', env: { ...process.env, HAYDN_MAX_SPACE_MB: String(roomMb), HAYDN_SPACES_CREATED_BY: 'everybody' } });
  await expect.poll(() => fetch(`http://127.0.0.1:${PORT}/v1/health`).then(() => true, () => false), { timeout: 20_000 }).toBe(true);
}
async function stopHub() {
  const old = hub;
  hub = undefined;
  if (old && old.exitCode === null) await new Promise((done) => { old.once('exit', done); old.kill(); });
}

const SHORTER = 'A shorter time starts 24 hours after you save it. Until then you can undo it here.';

test.beforeAll(async ({ phones: { alice, bob } }) => {
  mkdirSync(data);
  await startHub(20);
  for (const phone of [alice, bob]) {
    allow(phone);
    await phone.launchApp(APP);
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
  }
});
test.afterAll(async ({ phones: { alice, bob } }) => {
  await stopHub();
  rmSync(folder, { recursive: true, force: true });
  adb(alice, 'shell', `rm -f /sdcard/Pictures/keeps-* /sdcard/Download/keeps-*`);
  adb(bob, 'shell', `rm -f /sdcard/Pictures/keeps-* /sdcard/Download/keeps-*`);
});

async function tap(phone: Phone, label: string | RegExp, last = false) {
  await tapInSheet(phone, last ? text(phone, label).last() : text(phone, label).first());
}
async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}
async function openInfo(phone: Phone) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').first().tap();
  await expect(text(phone, 'Members').first()).toBeVisible();
}
async function openSettings(phone: Phone) {
  await openInfo(phone);
  await tap(phone, 'Channel settings');
  // The button is below everything about files.
  await text(phone, 'Save channel').scrollIntoViewIfNeeded({ maxSwipes: 15 });
}
async function says(phone: Phone, choice: keyof typeof HINTS) {
  await expect(text(phone, HINTS[choice])).toBeVisible();
}
async function choose(phone: Phone, choice: keyof typeof HINTS) {
  await tap(phone, choice, true);
  await says(phone, choice);
  await tap(phone, 'Save channel');
  await expect(text(phone, 'Channel settings saved.')).toBeVisible({ timeout: 45_000 });
  await closeSheet(phone);
}
async function moderator(alice: Phone) {
  await openInfo(alice);
  await tap(alice, 'Members');
  await tap(alice, 'Bob');
  await tap(alice, 'Moderator', true);
  await tap(alice, 'Save roles');
  await expect(text(alice, 'Roles saved.')).toBeVisible();
  await closeSheet(alice);
}

async function newChannel(alice: Phone, bob: Phone, name: string) {
  const channels = alice.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await alice.screen.getByLabel('Create channel').tap();
  await fill(alice.screen.getByRole('textfield').first(), name);
  await alice.screen.keyboard.hide();
  await tap(alice, 'Create Channel', true);
  const shown = bob.screen.getByLabel('Show channels or swipe right');
  if (await shown.isVisible()) await shown.tap();
  await expect(text(bob, name).first()).toBeVisible({ timeout: 45_000 });
}
async function logSays(phone: Phone, ...lines: RegExp[]) {
  await openInfo(phone);
  await tap(phone, 'Moderation log');
  for (const line of lines) {
    await text(phone, line).first().scrollIntoViewIfNeeded({ maxSwipes: 12 });
    await expect(text(phone, line).first()).toBeVisible();
  }
  await closeSheet(phone);
}

test('a channel keeps its files longer at once, and shorter only after a day, which only admins can choose', async ({ phones: { alice, bob } }) => {
  test.setTimeout(480_000);
  await openInfo(bob);
  await expect(text(bob, 'Channel settings')).not.toBeVisible();
  await closeSheet(bob);
  const channel = `keeps-${tag}`;
  await newChannel(alice, bob, channel);
  for (const phone of [alice, bob]) await openChannel(phone, channel);

  await moderator(alice);
  await expect.poll(async () => {
    await openInfo(bob);
    if (await text(bob, 'Channel settings').isVisible()) return true;
    await closeSheet(bob);
    return false;
  }, { timeout: 60_000 }).toBe(true);
  await closeSheet(bob);
  // Bob can make the time longer, but not shorter.
  await openSettings(bob);
  await says(bob, 'Automatic');
  await expect(text(bob, 'Only admins can make this time shorter.')).toBeVisible();
  await tap(bob, '7 days', true);
  await wait(1);
  await says(bob, 'Automatic');
  await choose(bob, 'Forever');

  await wait(3);
  await openSettings(alice);
  await says(alice, 'Forever');
  await expect(text(alice, 'Only admins can make this time shorter.')).not.toBeVisible();
  await expect(text(alice, SHORTER)).not.toBeVisible();
  await tap(alice, '7 days', true);
  await says(alice, '7 days');
  await expect(text(alice, SHORTER)).toBeVisible();
  await tap(alice, 'Save channel');
  await expect(text(alice, 'Channel settings saved.')).toBeVisible({ timeout: 45_000 });
  await closeSheet(alice);

  await openSettings(alice);
  await expect(text(alice, /^Until .+ it is still “Forever”\. Nothing is deleted before that\.$/)).toBeVisible();
  await tap(alice, 'Undo the shorter time');
  await expect(text(alice, 'Files here stay as long as before.')).toBeVisible({ timeout: 45_000 });
  await closeSheet(alice);
  await openSettings(alice);
  await says(alice, 'Forever');
  await expect(text(alice, 'Undo the shorter time')).not.toBeVisible();
  await closeSheet(alice);
  await logSays(alice, new RegExp(`^Alice set how long files stay in #${channel}: 7 days`), new RegExp(`^Bob set how long files stay in #${channel}: Forever`));
  await moderator(alice);
});

/** The files of a channel on the hub, with their sizes. Each part is a file of its own there: its ID, the size of the whole and which part it is. */
function files(channel: string): Map<string, number> {
  const place = join(data, 'spaces', id, 'channels', channel, 'files');
  const first = (existsSync(place) ? readdirSync(place) : []).map((name) => /^([0-9a-f]{64})\.(\d+)\.0$/.exec(name));
  return new Map(first.flatMap((found): [string, number][] => (found ? [[found[1], Number(found[2])]] : [])));
}
const largest = (channel: string) => [...files(channel)].sort((a, b) => b[1] - a[1])[0]?.[0];
const NEW_HERE = 'Not sent. This Space asks new members to wait before they send files. You can write already.';
let quiet = '';
let lost = '';
let kept = '';
const photos = (phone: Phone) => phone.screen.getByLabel('Photo', { exact: true });

async function sendPicture(phone: Phone, name: string, content: Buffer) {
  writeFileSync(join(folder, name), content);
  pushFile(phone, join(folder, name), `/sdcard/Pictures/${name}`);
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Attach photo or file').tap();
  await text(phone, 'Photo').first().tap();
  await sendNewestPhoto(phone, name);
}

async function newSpace(alice: Phone, bob: Phone, name: string) {
  await alice.screen.keyboard.hide();
  const channels = alice.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), name);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await alice.screen.getByLabel('Close Invite people').tap();
  await joinSpace(bob, name, `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`);
}

async function sendFile(phone: Phone, name: string, bytes: number) {
  writeFileSync(join(folder, name), randomBytes(bytes));
  pushFile(phone, join(folder, name), `/sdcard/Download/${name}`);
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Attach photo or file').tap();
  await openFiles(phone);
  await text(phone, name).first().tap();
  await expect(text(phone, 'To #general')).toBeVisible();
  await text(phone, 'Send').last().tap();
}

test('GIFs that are sent many times take no room from photos', async ({ phones: { alice, bob } }) => {
  test.setTimeout(600_000);
  await newSpace(alice, bob, `Small ${tag}`);
  await newChannel(alice, bob, `quiet-${tag}`);
  for (const [channel, line] of [[`quiet-${tag}`, `Quiet one ${tag}`], ['general', `Busy one ${tag}`]]) {
    for (const phone of [alice, bob]) await openChannel(phone, channel);
    await send(alice, line);
    await expect(text(bob, line)).toBeVisible();
    await sendPicture(alice, `keeps-${channel}-${tag}.png`, noisyPng(700, 700));
    await arrivesBelow(bob, photos(bob), line);
  }
  // Its name on the hub is its ID there.
  quiet = readdirSync(join(data, 'spaces', id, 'channels')).find((name) => name !== 'general' && files(name).size > 0)!;
  [kept, lost] = [largest(quiet), largest('general')];
  expect(kept && lost).toBeTruthy();

  // Each takes 4 MB with what hides its real size, so without a limit of their own the fourth would push out photos.
  for (let i = 1; i <= 5; i++) {
    const before = files('general').size;
    const line = `GIF ${i} ${tag}`;
    await send(alice, line);
    await sendPicture(alice, `keeps-${i}-${tag}.gif`, noisyGif(800, 700));
    await arrivesBelow(bob, bob.screen.getByLabel('Animated GIF', { exact: true }), line, 60_000);
    console.log(`GIF ${i}: ${before} files before, now ${files('general').size}`);
  }
  expect(files(quiet).has(kept)).toBe(true);
  expect(files('general').has(lost)).toBe(true);
  // The newest one stays, the others made room.
  await expect.poll(() => [...files('general').values()].filter((bytes) => bytes > MB * 3).length, { timeout: 15_000 }).toBe(1);
});

test('when the Space is full, the busy channel loses its oldest photo and the quiet one keeps its own', async ({ phones: { alice, bob } }) => {
  test.setTimeout(600_000);
  const before = `Busy one ${tag}`;
  for (let i = 1; i <= 4; i++) {
    const name = `keeps-${i}-${tag}.bin`;
    await sendFile(alice, name, 3 * MB);
    await expect(text(bob, name).last()).toBeVisible({ timeout: 60_000 });
    console.log(`file ${i}: general has ${[...files('general').values()].map((bytes) => (bytes / MB).toFixed(1)).join(' ')} MB`);
  }
  expect(files('general').has(lost)).toBe(false);
  expect(files(quiet).has(kept)).toBe(true);

  // The message is still there, also for an app that has nothing kept, and says that the photo is gone.
  adb(bob, 'shell', `am force-stop ${APP}`);
  adb(bob, 'shell', `run-as ${APP} sh -c 'rm -rf cache/*'`);
  await bob.launchApp(APP);
  await openTab(bob, 'Spaces');
  await openChannel(bob, 'general');
  for (let i = 0; i < 12 && !(await text(bob, before).isVisible()); i++) await bob.screen.swipe('down');
  await expect(text(bob, before)).toBeVisible();
  await expect(text(bob, 'This photo is no longer available').first()).toBeVisible({ timeout: 45_000 });

  await openChannel(bob, `quiet-${tag}`);
  await arrivesBelow(bob, photos(bob), `Quiet one ${tag}`);
});

const added = (before: Map<string, number>) => [...files('general').keys()].filter((name) => !before.has(name));
let pinned: string[] = [];
let theirs: string[] = [];

test('new members can be asked to wait before they send photos', async ({ phones: { alice, bob } }) => {
  test.setTimeout(480_000);
  // 30 MB for files, of which 6 MB of older ones may go in a day.
  await startHub(40);
  await newSpace(alice, bob, `Flood ${tag}`);
  for (const phone of [alice, bob]) await openChannel(phone, 'general');
  const waits = async (choice: string) => {
    await openInfo(alice);
    await tap(alice, 'Files from new members');
    await tap(alice, choice, true);
    await expect(text(alice, 'Saved.')).toBeVisible({ timeout: 30_000 });
    await closeSheet(alice);
  };
  await waits('1 hour');
  const before = files('general');
  await sendPicture(bob, `keeps-new-${tag}.png`, readFileSync(join(__dirname, 'fixtures/photo.png')));
  await expect(text(bob, NEW_HERE)).toBeVisible({ timeout: 60_000 });
  await send(bob, `Only words ${tag}`);
  await expect(text(alice, `Only words ${tag}`)).toBeVisible();
  expect(added(before)).toEqual([]);

  await waits('Off');
  await bob.screen.keyboard.hide();
  await text(bob, 'Try again').last().tap();
  await expect(photos(alice).first()).toBeVisible({ timeout: 60_000 });
  await expect(text(bob, NEW_HERE)).not.toBeVisible();
  pinned = added(before);
  expect(pinned.length).toBeGreaterThan(0);
  // It stays when Bob is banned later.
  await expect.poll(async () => {
    if (!(await alice.screen.getByLabel('Reply to message').isVisible())) await photos(alice).first().longPress();
    return alice.screen.getByLabel('Reply to message').isVisible();
  }, { timeout: 15_000 }).toBe(true);
  await tapAction(alice, 'Pin message');
  await expect(alice.screen.getByLabel('Pinned', { exact: true }).first()).toBeVisible({ timeout: 30_000 });
});

/** Everything in the channel becomes two days older. The hub must be off. Each message is there as its length, a checksum and JSON. */
function twoDaysAgo(channel: string) {
  const place = join(data, 'spaces', id, 'channels', channel);
  let count = 0;
  for (const name of readdirSync(place).filter((one) => /^seg-\d+\.log$/.test(one))) {
    const raw = readFileSync(join(place, name));
    for (let at = 0; at < raw.length; ) {
      const length = raw.readUInt32BE(at);
      const message = raw.toString('utf8', at + 8, at + 8 + length);
      const older = Buffer.from(message.replace(/"created_at_ms":(\d+)/, (_, ms) => `"created_at_ms":${Number(ms) - 48 * 3_600_000}`));
      expect(older.length).toBe(length);
      older.copy(raw, at + 8);
      raw.writeUInt32BE(crc32(older), at + 4);
      at += 8 + length;
      count++;
    }
    writeFileSync(join(place, name), raw);
  }
  return count;
}

test('a flood of files is stopped for the day, and the admins hear of it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(900_000);
  const sent = async (from: Phone, to: Phone, name: string, bytes: number) => {
    await sendFile(from, name, bytes);
    await expect(text(to, name).last()).toBeVisible({ timeout: 90_000 });
  };
  // They take 4, 4, 12, 4, 4 and 1 MB with what hides their real size, and the pinned photo a bit too. So one more doesn't fit.
  for (const [i, mb] of [3, 3, 11, 3, 3, 0.9].entries()) await sent(alice, bob, `keeps-old${i}-${tag}.bin`, mb * MB);
  await stopHub();
  expect(twoDaysAgo('general')).toBeGreaterThan(6);
  await startHub(40);

  const before = files('general');
  await sent(bob, alice, `keeps-bob1-${tag}.bin`, 0.9 * MB);
  theirs = added(before);
  expect(theirs.length).toBe(1);
  const gone = [...before.keys()].filter((name) => !files('general').has(name));
  expect(gone.length).toBe(1);
  for (let i = 0; i < 3; i++) await sent(alice, bob, `keeps-more${i}-${tag}.bin`, 0.9 * MB);
  expect(notifications(alice)).not.toContain('Too many files');

  adb(alice, 'shell', 'input keyevent KEYCODE_HOME');
  const full = files('general');
  await sendFile(bob, `keeps-bob2-${tag}.bin`, 0.9 * MB);
  await expect(text(bob, 'Not sent. Too many files came into this Space today. Try again tomorrow. Messages without files still go.')).toBeVisible({ timeout: 90_000 });
  expect([...files('general').keys()].sort()).toEqual([...full.keys()].sort());
  await expect.poll(() => notifications(alice), { timeout: 120_000 })
    .toContain('Too many files came into one of your Spaces today. The moderation log says where and from whom.');
  // A mention next to it is an alert of its own, and neither takes the place of the other.
  await bob.screen.getByRole('textfield').last().tap();
  adb(bob, 'shell', "input text '@al'");
  await expect(bob.screen.getByLabel('People to mention')).toBeVisible();
  await text(bob, 'Alice').last().tap();
  adb(bob, 'shell', `input text 'help${tag}'`);
  await bob.screen.getByLabel('Send message').tap();
  await expect.poll(() => notifications(alice), { timeout: 60_000 }).toContain('Somebody mentioned you in a Space');
  expect(notifications(alice)).toContain('Too many files came into one of your Spaces today.');
  await send(bob, `Still words ${tag}`);
  await alice.launchApp(APP);
  await openTab(alice, 'Spaces');
  await openChannel(alice, 'general');
  await expect(text(alice, `Still words ${tag}`)).toBeVisible({ timeout: 45_000 });
  await expect.poll(() => notifications(alice)).not.toContain('Somebody mentioned you');
  // Nothing in the Space says this, so opening it doesn't take the alert away.
  expect(notifications(alice)).toContain('Too many files came into one of your Spaces today.');
  await logSays(alice, /^Too many files came in on this day, most of them in #general, and there from (Alice|Bob)\. Whoever sent many had to wait until the next day\./);
});

test('a ban can take the files of that person with it, but not the pinned ones', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  for (const name of [...pinned, ...theirs]) expect(files('general').has(name)).toBe(true);
  const others = [...files('general').keys()].filter((name) => !theirs.includes(name)).sort();
  await openInfo(alice);
  await tap(alice, 'Members');
  await tap(alice, 'Bob');
  await tap(alice, 'Ban member');
  const box = text(alice, 'Delete their photos and files too. Pinned ones stay.');
  await expect(box).toBeVisible();
  await box.tap();
  await text(alice, 'Ban member').last().tap();
  await expect(text(alice, 'Member banned.')).toBeVisible({ timeout: 45_000 });
  await closeSheet(alice);
  await expect.poll(() => [...files('general').keys()].sort(), { timeout: 20_000 }).toEqual(others);
  await logSays(alice, /^Alice banned Bob and deleted their files/);
  await expect(text(bob, `Flood ${tag}`)).not.toBeVisible({ timeout: 60_000 });
});
