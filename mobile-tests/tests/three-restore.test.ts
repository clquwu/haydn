import { execFileSync, spawn } from 'node:child_process';
import { mkdtempSync, renameSync, rmSync } from 'node:fs';
import { connect } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { expect, type Phone } from './support/phones';
import { createAccount, openChat, openTab, inviteLink, send, text } from './support/haydn';
import { startOver, test } from './support/three';

startOver();

// A server of its own that loses its data and comes back from its backup. Needs HAYDN_PHONE_C.
const program = join(process.env.HAYDN_BIN ?? join(__dirname, '../../../haydn-nodes/target/release'), 'haydn-relay');
const PORT = 8797;
const ADDRESS = `http://10.0.2.2:${PORT}`;
let home = '';
let data = '';
let running: number | undefined;
let backupKey = '';

const listening = () => new Promise<boolean>((done) => {
  const socket = connect(PORT, '127.0.0.1', () => { socket.destroy(); done(true); }).on('error', () => done(false));
});

async function start() {
  // Or the test would talk to somebody else's server.
  expect(await listening(), `port ${PORT} is in use`).toBe(false);
  const server = spawn(program, ['--listen', `127.0.0.1:${PORT}`, '--public-origin', ADDRESS, '--data-dir', data, '--operator', 'Haydn-Test-Restore'],
    { stdio: 'ignore', detached: true });
  server.unref();
  running = server.pid;
  await expect.poll(listening, { timeout: 20_000 }).toBe(true);
}

async function stop() {
  if (!running) return;
  process.kill(running);
  running = undefined;
  await expect.poll(listening, { timeout: 40_000 }).toBe(false);
}

const run = (...args: string[]) => execFileSync(program, args, {
  encoding: 'utf8',
  env: { ...process.env, HAYDN_BACKUP_DIR: join(home, 'backups'), HAYDN_BACKUP_KEY: backupKey, HAYDN_MIN_FREE_DISK_MB: '1' },
});

async function startChat(host: Phone, guest: Phone, name: string) {
  await openTab(host, 'Chats');
  await host.screen.getByLabel('New chat').tap();
  await text(host, 'Create one-time invite').tap();
  await expect(text(host, 'Copy link')).toBeVisible();
  await guest.openUrl(await inviteLink(host));
  await expect(text(guest, /^Send (private )?request$/)).toBeVisible();
  await guest.screen.keyboard.hide();
  await text(guest, /^Send (private )?request$/).tap();
  await text(host, 'Requests (1)').tap({ timeout: 45_000 });
  await text(host, 'Accept').tap();
  await expect(text(host, 'Only people in this chat can read messages')).toBeVisible();
  await openChat(guest, 'Alice');
  await send(guest, `${name} says hello`);
  await expect(text(host, `${name} says hello`)).toHaveCount(1, { timeout: 60_000 });
}

test.beforeAll(async () => {
  home = mkdtempSync(join(tmpdir(), 'haydn-restore-'));
  data = join(home, 'data');
  backupKey = execFileSync(program, ['backup-key', join(home, 'secret')], { encoding: 'utf8' }).trim().split('=')[1];
  await start();
});
test.afterAll(async () => {
  await stop();
  if (home) rmSync(home, { recursive: true });
});

test('a chat goes on after the server was restored from a backup', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(300_000);
  await createAccount(alice, 'Alice', undefined, ADDRESS);
  await createAccount(bob, 'Bob', undefined, ADDRESS);
  await startChat(alice, bob, 'Bob');
  run('backup', '--data-dir', data, '--once');

  // All of this is newer than the backup.
  await send(alice, 'After the backup');
  await expect(text(bob, 'After the backup')).toHaveCount(1);
  await createAccount(carol, 'Carol', undefined, ADDRESS);
  // Within the hour this only saves what was deleted, so the restore still gets accounts and chats from before.
  run('backup', '--data-dir', data, '--once');

  await stop();
  renameSync(data, join(home, 'lost'));
  console.log(run('restore', '--secret', join(home, 'secret'), '--to', join(home, 'restored'), '--replace', data));
  await start();

  await send(bob, 'After the restore');
  await expect(text(alice, 'After the restore')).toHaveCount(1, { timeout: 90_000 });
  await send(alice, 'And back');
  await expect(text(bob, 'And back')).toHaveCount(1, { timeout: 60_000 });
  await expect(text(bob, 'After the backup')).toHaveCount(1);
});

test('an account made after the backup still works', async ({ phones: { alice }, carol }) => {
  test.setTimeout(180_000);
  await startChat(alice, carol, 'Carol');
  await send(alice, 'Welcome Carol');
  await expect(text(carol, 'Welcome Carol')).toHaveCount(1);
});
