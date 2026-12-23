import { execFileSync, spawn } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { connect } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { expect, test, type Phone } from './support/phones';
import { adb, createAccount, fill, openChat, openTab, scanQr, send, servers, text } from './support/haydn';

test.describe.configure({ mode: 'serial' });

// Two servers of its own. Phones reach them through `adb reverse`, so a phone can be cut off from one of them.
const bin = process.env.HAYDN_BIN ?? join(__dirname, '../../../haydn-nodes/target/release');
const TARGET = 8797;
const FORWARDER = 8798;
const address = (port: number) => `http://127.0.0.1:${port}`;
const data = mkdtempSync(join(tmpdir(), 'haydn-forwarding-'));
const running = new Map<number, number>();

const listening = (port: number) => new Promise<boolean>((done) => {
  const socket = connect(port, '127.0.0.1', () => { socket.destroy(); done(true); }).on('error', () => done(false));
});

async function start(port: number, other: number) {
  const server = spawn(join(bin, 'haydn-relay'), [
    '--listen', `127.0.0.1:${port}`, '--public-origin', `127.0.0.1:${port}`, '--data-dir', join(data, `${port}`), '--operator', `Haydn-Test-${port}`,
  ], { env: { ...process.env, HAYDN_OHTTP_ALLOWED_TARGETS: address(other) }, stdio: 'ignore', detached: true });
  server.unref();
  running.set(port, server.pid!);
  await expect.poll(() => listening(port), { timeout: 20_000 }).toBe(true);
}

async function stop(port: number) {
  const pid = running.get(port);
  if (!pid) return;
  running.delete(port);
  process.kill(pid);
  await expect.poll(() => listening(port), { timeout: 10_000 }).toBe(false);
}

// The test tool now and then drops these routes, so they are set again every second.
const routes = new Map<Phone, Set<number>>();
const route = (phone: Phone, port: number) => adb(phone, 'reverse', `tcp:${port}`, `tcp:${port}`);
const keepRoutes = setInterval(() => {
  for (const [phone, ports] of routes) for (const port of ports) try { route(phone, port); } catch { /* Next second. */ }
}, 1_000);
const allow = (phone: Phone, port: number) => {
  routes.set(phone, (routes.get(phone) ?? new Set()).add(port));
  route(phone, port);
};
const cutOff = (phone: Phone, port: number) => {
  routes.get(phone)?.delete(port);
  if (adb(phone, 'reverse', '--list').includes(`tcp:${port} `)) adb(phone, 'reverse', '--remove', `tcp:${port}`);
};

async function useForwarder(phone: Phone) {
  await openTab(phone, 'You');
  await text(phone, /^Network privacy/).scrollIntoViewIfNeeded();
  await text(phone, /^Network privacy/).tap();
  await expect(text(phone, '2-hop OHTTP gateway URL')).toHaveCount(1);
  await fill(phone.screen.getByRole('textfield').nth(1), address(FORWARDER));
  await phone.screen.keyboard.hide();
  await text(phone, 'Save network settings').scrollIntoViewIfNeeded();
  await text(phone, 'Save network settings').tap();
  await expect(text(phone, 'Save network settings')).toHaveCount(0);
  await openTab(phone, 'Chats');
}

// Before the phones are used for the first time, which opens the app.
test.beforeAll(() => servers('apps'));
test.beforeAll(async ({ phones: { alice, bob } }) => {
  await start(TARGET, FORWARDER);
  await start(FORWARDER, TARGET);
  for (const phone of [alice, bob]) for (const port of [TARGET, FORWARDER]) allow(phone, port);
});

test.afterAll(async ({ phones: { alice, bob } }) => {
  clearInterval(keepRoutes);
  // Only these two: the test tool may use others.
  for (const phone of [alice, bob]) for (const port of [TARGET, FORWARDER]) cutOff(phone, port);
  for (const port of [TARGET, FORWARDER]) await stop(port);
  rmSync(data, { recursive: true });
});

test('everything works on phones that can only reach the forwarding server', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await createAccount(alice, 'Alice', undefined, address(TARGET));
  await createAccount(bob, 'Bob', undefined, address(TARGET));
  for (const phone of [alice, bob]) {
    await useForwarder(phone);
    cutOff(phone, TARGET);
  }
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await expect(text(alice, 'Copy link')).toBeVisible();
  await bob.openUrl(await scanQr(alice));
  await expect(text(bob, /^Send (private )?request$/)).toBeVisible();
  await bob.screen.keyboard.hide();
  await text(bob, /^Send (private )?request$/).tap();
  await text(alice, 'Requests (1)').tap({ timeout: 45_000 });
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await send(bob, 'Through another server');
  await expect(text(alice, 'Through another server')).toHaveCount(1, { timeout: 60_000 });
  await send(alice, 'And back');
  await expect(text(bob, 'And back')).toHaveCount(1);
});

test('nothing goes around a forwarding server that is down', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  for (const phone of [alice, bob]) allow(phone, TARGET);
  await stop(FORWARDER);
  await send(alice, 'Waits for the server');
  await new Promise((done) => setTimeout(done, 15_000));
  await expect(text(bob, 'Waits for the server')).toHaveCount(0);
  await start(FORWARDER, TARGET);
  await expect(text(bob, 'Waits for the server')).toHaveCount(1, { timeout: 60_000 });
});

test('a server that comes back with a different key gets nothing', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  const db = join(data, `${TARGET}`, 'haydn_relay_meta.sqlite');
  const sql = (command: string) => execFileSync('sqlite3', [db, command], { encoding: 'utf8' }).trim();
  await stop(TARGET);
  const key = sql('SELECT hex(private_key) FROM node_identity');
  sql(`UPDATE node_identity SET private_key = x'${'42'.repeat(32)}'`);
  await start(TARGET, FORWARDER);
  await send(alice, 'Not for an impostor');
  await new Promise((done) => setTimeout(done, 15_000));
  await expect(text(bob, 'Not for an impostor')).toHaveCount(0);
  await stop(TARGET);
  sql(`UPDATE node_identity SET private_key = x'${key}'`);
  await start(TARGET, FORWARDER);
  await expect(text(bob, 'Not for an impostor')).toHaveCount(1, { timeout: 90_000 });
});
