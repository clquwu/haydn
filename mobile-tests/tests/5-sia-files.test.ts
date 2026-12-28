import { execFileSync, spawn, type ChildProcess } from 'node:child_process';
import { join } from 'node:path';
import { APP as app, expect, test, type Phone } from './support/phones';
import { adb, openChat, pushFixture, send, servers, settingsRow, sendNewestPhoto, text } from './support/haydn';

// Files straight from the Sia nodes, with a small Sia on this computer. Needs the chat between Alice and Bob from
// 1-chat.test.ts. The real Sia is never used.
const tag = Date.now().toString(36).slice(-4);
const bin = process.env.HAYDN_BIN ?? join(__dirname, '../../../haydn-nodes/target/release');
const settings = {
  HAYDN_FILE_STORAGE: 'indexd', HAYDN_SIA_INDEXER_URL: 'http://127.0.0.1:8796', HAYDN_SIA_APP_KEY: '42'.repeat(32),
  HAYDN_SIA_SERVER_ID: 'test', HAYDN_SIA_DELETER: 'true', HAYDN_SIA_TICKETS: 'true',
};
let sia: ChildProcess | undefined;
let sent = 0;
test.describe.configure({ mode: 'serial' });
test.skip(!!process.env.HAYDN_RELAY_URL, 'Only the local servers can use the local Sia.');

const database = (server: string, question: string) => execFileSync('sqlite3', [
  '-cmd', '.timeout 5000', join(__dirname, `../.run/${server}-data/haydn_relay_meta.sqlite`), question], { encoding: 'utf8' }).trim();
const both = (question: string) => ['relay', 'relay2'].map((server) => database(server, question));
const log = (phone: Phone) => adb(phone, 'logcat', '-d', '-s', 'HaydnSia:*');
const gif = (phone: Phone) => phone.screen.getByLabel('Animated GIF', { exact: true });

/** Bob's phone is off while Alice sends a GIF and the server puts it on Sia. */
async function sendWhileBobIsAway(alice: Phone, bob: Phone) {
  adb(bob, 'shell', 'am', 'force-stop', app);
  const files = () => both('SELECT COUNT(*) FROM files WHERE ready = 1').map(Number).reduce((a, b) => a + b);
  await openChat(alice, 'Bob');
  await send(alice, `Look ${++sent} ${tag}`);
  const before = files();
  pushFixture(alice, 'moving.gif', `/sdcard/Pictures/sia-${sent}-${tag}.gif`);
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await sendNewestPhoto(alice);
  await expect.poll(files, { timeout: 30_000 }).toBeGreaterThan(before);
  // Files wait 15 minutes for others, and once a minute the server looks for some.
  both('UPDATE files SET expires_at_ms = expires_at_ms - 1600000 WHERE sia < 3');
  await expect.poll(() => both('SELECT COUNT(*) FROM files WHERE ready = 1 AND sia < 3').join(), { timeout: 150_000, intervals: [2_000] }).toBe('0,0');
  adb(bob, 'logcat', '-c');
}

async function open(bob: Phone) {
  adb(bob, 'shell', 'am', 'start', '-n', `${app}/.MainActivity`);
  await openChat(bob, 'Alice');
}

async function look(bob: Phone) {
  await open(bob);
  await expect(text(bob, `Look ${sent} ${tag}`)).toBeVisible({ timeout: 45_000 });
}

/** The server's copy is damaged, and so is what it knows about the file, so it never sends it. */
const breakNewest = () => both(`UPDATE files SET sha256 = '${'0'.repeat(64)}' WHERE expires_at_ms = (SELECT MAX(expires_at_ms) FROM files)`);

test.beforeAll(async () => {
  sia = spawn(join(bin, 'sia-standin'), ['--port', '8796', '--reached-at', '10.0.2.2'], { stdio: 'ignore' });
  Object.assign(process.env, settings);
  await new Promise((done) => setTimeout(done, 1_000));
  servers('servers');
});

test.afterAll(async () => {
  sia?.kill();
  for (const name of Object.keys(settings)) delete process.env[name];
  servers('servers');
});

test('a file comes straight from the nodes', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await sendWhileBobIsAway(alice, bob);
  await look(bob);
  await expect(gif(bob).last()).toBeVisible({ timeout: 45_000 });
  await expect.poll(() => log(bob), { timeout: 30_000 }).toMatch(/read \d+ bytes from nodes/);
});

test('when the nodes are gone it comes from the server by itself', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await sendWhileBobIsAway(alice, bob);
  sia!.kill('SIGUSR1');
  try {
    await look(bob);
    await expect.poll(() => log(bob), { timeout: 60_000 }).toMatch(/nodes didn't send a file/);
    await expect(gif(bob).last()).toBeVisible({ timeout: 30_000 });
    await expect(text(bob, 'Load files from Sia nodes?')).not.toBeVisible();
  } finally {
    sia!.kill('SIGUSR1');
  }
});

test('with the switch on nothing goes to the nodes without a yes', async ({ phones: { alice, bob } }) => {
  test.setTimeout(600_000);
  await (await settingsRow(bob, 'Hide from Sia nodes')).tap();
  await new Promise((done) => setTimeout(done, 1_000));
  await sendWhileBobIsAway(alice, bob);
  await look(bob);
  await expect(gif(bob).last()).toBeVisible({ timeout: 45_000 });
  expect(log(bob)).not.toMatch(/nodes/);

  // The server can't send this one.
  await sendWhileBobIsAway(alice, bob);
  breakNewest();
  await open(bob);
  const question = text(bob, 'Load files from Sia nodes?');
  await expect(question).toBeVisible({ timeout: 45_000 });
  await expect(text(bob, /they will see your IP address/)).toBeVisible();
  expect(log(bob)).not.toMatch(/nodes/);
  await text(bob, 'Wait for the servers').tap();
  await expect(question).not.toBeVisible();
  expect(log(bob)).not.toMatch(/nodes/);

  // The app forgets "wait" when it starts again. Once is once.
  for (const answer of ['Only this time', 'Always']) {
    adb(bob, 'shell', 'am', 'force-stop', app);
    if (answer === 'Always') { await sendWhileBobIsAway(alice, bob); breakNewest(); }
    await open(bob);
    await expect(question).toBeVisible({ timeout: 45_000 });
    await text(bob, answer).tap();
    await expect.poll(() => log(bob), { timeout: 45_000 }).toMatch(/read \d+ bytes from nodes/);
    await expect(question).not.toBeVisible();
    adb(bob, 'logcat', '-c');
  }
  // "Always" turned the switch off.
  await sendWhileBobIsAway(alice, bob);
  await look(bob);
  await expect.poll(() => log(bob), { timeout: 45_000 }).toMatch(/read \d+ bytes from nodes/);
  await expect(question).not.toBeVisible();
});
