import { execFileSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { closeSync, existsSync, mkdtempSync, openSync, readdirSync, readFileSync, rmSync, writeSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { addressServer } from './support/address-server';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, openChat, openFiles, openTab, pushFile, servers, setOffline, settingsRow, text } from './support/haydn';
import { open } from './support/quilibrium';

// Needs the chat between Alice and Bob from 1-chat.test.ts. Files over 7 MB go in pieces.
const tag = Date.now().toString(36).slice(-5);
const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
const PORT = 3491;
const MB = 1024 * 1024;
let address: Awaited<ReturnType<typeof addressServer>>;

test.beforeAll(async ({ phones: { alice, bob } }) => {
  address = await addressServer(PORT);
  for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} sh -c 'echo 10.0.2.2:${PORT} > files/address-servers'`);
});
test.afterAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    setOffline(phone, false);
    adb(phone, 'shell', `run-as ${APP} rm files/address-servers; rm -f /sdcard/Download/large-*`);
  }
  await address.stop();
  rmSync(folder, { recursive: true, force: true });
});
test.beforeEach(async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  for (const phone of [alice, bob]) adb(phone, 'logcat', '-c');
});

/** Its SHA-256. */
async function sendFile(phone: Phone, name: string, bytes: number) {
  const path = join(folder, name);
  const file = openSync(path, 'w');
  for (let at = 0; at < bytes; at += MB) writeSync(file, randomBytes(Math.min(MB, bytes - at)));
  closeSync(file);
  pushFile(phone, path, `/sdcard/Download/${name}`);
  const hash = createHash('sha256').update(readFileSync(path)).digest('hex');
  rmSync(path);
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Attach photo or file').tap();
  await openFiles(phone);
  await text(phone, name).first().tap();
  await text(phone, 'Send').tap();
  return hash;
}

/** The line below the file with this size. Every test has another one, because earlier files are still on the screen. */
const says = (mb: number, what: string) => new RegExp(`${mb}\\.0 MB · ${what}`);

/** Saves what is on the phone, and compares it. */
async function saves(phone: Phone, name: string, hash: string, mb: number) {
  await text(phone, says(mb, 'Tap to save')).first().tap();
  await text(phone, /^save$/i).tap();
  await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible();
  await expect.poll(() => adb(phone, 'shell', `sha256sum '/sdcard/Download/${name}' 2>/dev/null || true`).split(' ')[0], { timeout: 60_000 }).toBe(hash);
}

const log = (phone: Phone) => adb(phone, 'logcat', '-d', '-s', 'HaydnLarge:*').toString();

test('12 MB go straight to the other phone and are the same there', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  const name = `large-${tag}-a.bin`;
  const began = Date.now();
  const hash = await sendFile(alice, name, 12 * MB + 12345);
  await expect(text(bob, name).first()).toBeVisible({ timeout: 60_000 });
  await sees(bob, says(12, 'Tap to save'), 60_000);
  console.log(`12 MB after ${Date.now() - began} ms`);
  expect(log(alice)).toMatch(/sent \d+ pieces directly/);
  await saves(bob, name, hash, 12);
});

test('120 MB wait for a tap, and go on after the connection was lost', async ({ phones: { alice, bob } }) => {
  test.setTimeout(480_000);
  const name = `large-${tag}-b.bin`;
  const hash = await sendFile(alice, name, 120 * MB);
  await sees(bob, says(120, 'Tap to get it'), 90_000);
  await expect(text(alice, says(120, 'Sends when you’re both online')).first()).toBeVisible();
  const began = Date.now();
  await text(bob, says(120, 'Tap to get it')).first().tap();
  await sees(bob, says(120, 'Getting it'), 30_000);
  await expect(text(alice, says(120, 'Sending')).first()).toBeVisible();
  await expect.poll(() => Number(log(bob).match(/kept (\d+) of/g)?.at(-1)?.match(/\d+/)?.[0] ?? 0), { timeout: 60_000 }).toBeGreaterThan(3);
  setOffline(bob, true);
  await new Promise((done) => setTimeout(done, 12_000));
  setOffline(bob, false);
  await sees(bob, says(120, 'Tap to save'), 240_000);
  console.log(`120 MB after ${Date.now() - began} ms, with a break`);
  // Not from the beginning again.
  expect(log(bob)).toMatch(/begins with [1-9]\d* of 31/);
  await saves(bob, name, hash, 120);
});

test('a file for a phone that is off comes from the servers, without the one who sent it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  const name = `large-${tag}-c.bin`;
  adb(bob, 'shell', `am force-stop ${APP}`);
  const hash = await sendFile(alice, name, 9 * MB);
  await expect.poll(() => log(alice), { timeout: 90_000 }).toMatch(/on [12] servers?/);
  // Then Bob still has to hear of it. If the app ends before that, he does once Alice opens it again.
  await new Promise((done) => setTimeout(done, 5_000));
  adb(alice, 'shell', `am force-stop ${APP}`);
  open(bob);
  await openChat(bob, 'Alice');
  await sees(bob, says(9, 'Tap to get it'), 90_000);
  await text(bob, says(9, 'Tap to get it')).first().tap();
  await sees(bob, says(9, 'Tap to save'), 90_000);
  await saves(bob, name, hash, 9);
  open(alice);
});

test('a large file for a phone that is off waits, and comes once both are there', async ({ phones: { alice, bob } }) => {
  test.setTimeout(480_000);
  const name = `large-${tag}-d.bin`;
  adb(bob, 'shell', `am force-stop ${APP}`);
  const hash = await sendFile(alice, name, 60 * MB);
  await sees(alice, says(60, 'Sends when you’re both online'), 90_000);
  adb(alice, 'shell', `am force-stop ${APP}`);
  open(bob);
  await openChat(bob, 'Alice');
  await sees(bob, says(60, 'Tap to get it'), 90_000);
  await text(bob, says(60, 'Tap to get it')).first().tap();
  await sees(bob, says(60, 'Arrives when you’re both online'), 30_000);
  await new Promise((done) => setTimeout(done, 65_000));
  open(alice);
  await sees(bob, says(60, 'Tap to save'), 180_000);
  await saves(bob, name, hash, 60);
});

// --- One of the two hides their IP address: a server passes the pieces on ---

const waitingPieces = () => ['relay-data', 'relay2-data'].map((name) => join(__dirname, '../.run', name)).flatMap((data) => (existsSync(join(data, 'passing')) ? readdirSync(join(data, 'passing')) : []));
const kept = (phone: Phone) => Number(log(phone).match(/kept (\d+) of/g)?.at(-1)?.match(/\d+/)?.[0] ?? 0);

/** How often Android ended the program that reads the screen. */
let endedReads = 0;
const MOST_ENDED_READS = 5;

/**
 * For steps that only look. When Android ends the program that reads the screen, it looks again after a few seconds. Every other
 * failure counts as always, and [ms] is for all tries together. That program ending more than five times in a file fails too.
 */
async function looks<T>(ms: number, look: (left: number) => Promise<T>): Promise<T> {
  const until = Date.now() + ms;
  for (;;) {
    try {
      return await look(Math.max(until - Date.now(), 1_000));
    } catch (e) {
      if (!/failed to dump UI[^]*"Killed"/.test(String(e)) || ++endedReads > MOST_ENDED_READS || Date.now() > until) throw e;
      console.log(`screen reading ended by Android: ${endedReads}`);
      await new Promise((done) => setTimeout(done, 4_000));
    }
  }
}
test.afterAll(() => console.log(`screen reading ended by Android in all: ${endedReads}`));

const sees = (phone: Phone, line: RegExp, ms: number) => looks(ms, (left) => expect(text(phone, line).first()).toBeVisible({ timeout: left }));

const HIDE = 'Hide my IP address from contacts';

type Seen = { text?: string; checked?: boolean; children?: Seen[] };

/**
 * Whether the switch in the settings is on. The row has to be on the screen. This reads with Mobilewright's own program: Android
 * ends every other one while that is connected. It only names switches that are on, so setHiding() looks again after its tap.
 */
function isHiding(phone: Phone) {
  const program = `mobilecli-${process.platform}-${process.arch === 'x64' ? 'amd64' : process.arch}`;
  const cli = join(__dirname, '../node_modules/@mobilenext', program, program);
  const screen = JSON.parse(execFileSync(cli, ['dump', 'ui', '--device', phone.id], { encoding: 'utf8', timeout: 30_000, stdio: 'pipe' }));
  let found: boolean | undefined;
  const look = (one: Seen, on: boolean) => {
    if (one.text === HIDE) found = on || one.checked === true;
    one.children?.forEach((child) => look(child, on || one.checked === true));
  };
  screen.data.elements.forEach((one: Seen) => look(one, false));
  if (found === undefined) throw new Error(`"${HIDE}" is not on the screen`);
  return found;
}

/** Only taps if it isn't like that already. */
async function setHiding(phone: Phone, other: string, on: boolean) {
  const row = await looks(60_000, () => settingsRow(phone, HIDE));
  if (await looks(30_000, async () => isHiding(phone)) !== on) {
    await row.tap();
    await looks(30_000, (left) => expect.poll(() => isHiding(phone), { timeout: left }).toBe(on));
  }
  await openTab(phone, 'Chats');
  await openChat(phone, other);
}

/** Starts the servers again with this much for each account in a day, or with the usual 200 MB. Their data stays. */
function passOnPerDay(mb?: number) {
  if (mb) process.env.HAYDN_MAX_PASSED_ON_MB_PER_DAY = String(mb);
  try {
    servers('servers');
  } finally {
    delete process.env.HAYDN_MAX_PASSED_ON_MB_PER_DAY;
  }
}

test('when all that an account may pass on in a day is used up, both phones say that it goes on tomorrow', async ({ phones: { alice, bob } }) => {
  test.setTimeout(420_000);
  // The same as with 200 MB, only sooner.
  passOnPerDay(20);
  await setHiding(bob, 'Alice', true);
  try {
    await sendFile(alice, `large-${tag}-e.bin`, 55 * MB);
    await sees(bob, says(55, 'Tap to get it'), 90_000);
    await text(bob, says(55, 'Tap to get it')).first().tap();
    for (const phone of [bob, alice]) await sees(phone, says(55, 'Goes on tomorrow'), 180_000);
    expect(kept(bob)).toBe(5);
    expect(log(alice)).toMatch(/no more today/);
    for (const phone of [alice, bob]) expect(log(phone)).not.toMatch(/pieces directly/);
    expect(waitingPieces()).toEqual([]);
  } finally {
    passOnPerDay();
    await setHiding(bob, 'Alice', false);
  }
});

test('with a hidden IP address it goes through a server, and goes on after the connection was lost', async ({ phones: { alice, bob } }) => {
  test.setTimeout(600_000);
  await setHiding(bob, 'Alice', true);
  try {
    const name = `large-${tag}-f.bin`;
    const hash = await sendFile(bob, name, 56 * MB);
    await sees(alice, says(56, 'Tap to get it'), 90_000);
    await text(alice, says(56, 'Tap to get it')).first().tap();
    await expect.poll(() => kept(alice), { timeout: 120_000 }).toBeGreaterThan(2);
    setOffline(alice, true);
    await new Promise((done) => setTimeout(done, 12_000));
    setOffline(alice, false);
    // Not only after the phone gave up waiting for a piece, which takes three minutes.
    await sees(alice, says(56, 'Tap to save'), 90_000);
    expect(log(alice)).toMatch(/asks for pieces through a server/);
    for (const phone of [alice, bob]) expect(log(phone)).not.toMatch(/pieces directly/);
    await expect.poll(waitingPieces, { timeout: 30_000 }).toEqual([]);
    await saves(alice, name, hash, 56);
  } finally {
    await setHiding(bob, 'Alice', false);
  }
});
