import { randomBytes } from 'node:crypto';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { expect, test, type Phone } from './support/phones';
import { createAccount, inviteLink, openChat, openFiles, pushFile, send, settingsRow, startOver, text } from './support/haydn';
import { address, localServers } from './support/local-servers';

test.describe.configure({ mode: 'serial' });

// A file above 512 KB is kept on one of the chat's two servers. Which one is up to the app.
const ONE = 8785;
const TWO = 8786;
const { start, stop, allow, ask, stopAll } = localServers('upload');
const files = (port: number) => Number(ask(port, 'SELECT COUNT(*) FROM files WHERE ready = 1 AND size > 524288'));
const small = (port: number) => Number(ask(port, 'SELECT COUNT(*) FROM files WHERE ready = 1 AND size <= 524288'));
const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
const tag = Date.now().toString(36).slice(-5);

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(async ({ phones: { alice, bob } }) => {
  await start(ONE, TWO);
  await start(TWO, ONE);
  for (const phone of [alice, bob]) for (const port of [ONE, TWO]) allow(phone, port);
});
test.afterAll(async () => {
  rmSync(folder, { recursive: true, force: true });
  await stopAll();
});

async function sendFile(from: Phone, to: Phone, name: string, bytes: number, waitMs = 40_000) {
  const called = `${name}-${tag}.bin`;
  writeFileSync(join(folder, called), randomBytes(bytes));
  pushFile(from, join(folder, called), `/sdcard/Download/${called}`);
  await from.screen.keyboard.hide();
  await from.screen.getByLabel('Attach photo or file').tap();
  await openFiles(from);
  await text(from, called).first().tap();
  await text(from, 'Send').tap();
  await expect(text(to, called).last()).toBeVisible({ timeout: waitMs });
}

/** Where a new large file went: '1 0' is the first server. */
async function goesTo(from: Phone, to: Phone, name: string) {
  const before = [ONE, TWO].map(files);
  await sendFile(from, to, name, 1_500_000);
  return [ONE, TWO].map((port, i) => files(port) - before[i]).join(' ');
}

test('a large file is on one server and a small one on both', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  const both = `${address(ONE)}, ${address(TWO)}`;
  await createAccount(alice, 'Alice', undefined, both);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, both);
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  // Otherwise files go straight to Bob's phone.
  await (await settingsRow(alice, 'Hide my IP address from contacts')).tap();
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await expect.poll(() => [ONE, TWO].map((port) => ask(port, 'SELECT COUNT(*) FROM mirrors')).join(' '), { timeout: 60_000 }).toBe('1 1');
  // Bob hears about the second server inside the chat.
  await send(alice, 'Now on two');
  await expect(text(bob, 'Now on two')).toBeVisible();
  expect(['1 0', '0 1']).toContain(await goesTo(alice, bob, 'one'));
  const before = [ONE, TWO].map(small);
  await sendFile(alice, bob, 'small', 200_000);
  expect([ONE, TWO].map((port, i) => small(port) - before[i])).toEqual([1, 1]);
});

for (const [name, port, other, expected] of [['first', ONE, TWO, '0 1'], ['second', TWO, ONE, '1 0']] as const) {
  test(`the other server gets it while the ${name} one has no room`, async ({ phones: { alice, bob } }) => {
    test.setTimeout(240_000);
    await stop(port);
    process.env.HAYDN_MIN_FREE_DISK_MB = '100000000';
    try { await start(port, other); } finally { delete process.env.HAYDN_MIN_FREE_DISK_MB; }
    // Twice: the first time it may only find out by asking.
    for (const n of [1, 2]) expect(await goesTo(alice, bob, `full-${name}-${n}`)).toBe(expected);
    await expect(text(alice, /Couldn’t send|no room/i)).toHaveCount(0);
    await stop(port);
    await start(port, other);
  });

  test(`and while the ${name} one is down`, async ({ phones: { alice, bob } }) => {
    test.setTimeout(240_000);
    const before = files(other);
    await stop(port);
    await sendFile(alice, bob, `down-${name}`, 1_500_000, 60_000);
    expect(files(other) - before).toBe(1);
    await start(port, other);
    await send(alice, `The ${name} is back`);
    await expect(text(bob, `The ${name} is back`)).toBeVisible({ timeout: 45_000 });
  });
}
