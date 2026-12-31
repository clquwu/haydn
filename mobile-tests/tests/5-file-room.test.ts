import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { expect, test, type Phone } from './support/phones';
import { openChat, openFiles, pushFile, settingsRow, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts, made by this run: the chat's account is new and has hardly any room.
const tag = Date.now().toString(36).slice(-5);
const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
const ask = (question: string) =>
  execFileSync('sqlite3', ['-readonly', join(__dirname, '../.run/relay-data/haydn_relay_meta.sqlite'), question], { encoding: 'utf8' }).trim();

test.afterAll(() => rmSync(folder, { recursive: true, force: true }));

async function sendFile(phone: Phone, name: string, bytes: number) {
  writeFileSync(join(folder, name), randomBytes(bytes));
  pushFile(phone, join(folder, name), `/sdcard/Download/${name}`);
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Attach photo or file').tap();
  await openFiles(phone);
  await text(phone, name).first().tap();
  await text(phone, 'Send').tap();
}

test('a new chat can send more than its own little room, and the server does not see who pays', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  // Otherwise files go straight to Bob's phone and need no room at all.
  await (await settingsRow(alice, 'Hide my IP address from contacts')).tap();
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  const before = Number(ask('SELECT COUNT(*) FROM vouchers_used'));
  for (const n of [1, 2, 3, 4, 5]) {
    const name = `room${n}-${tag}.bin`;
    await sendFile(alice, name, 2_900_000);
    await expect(text(bob, name).last()).toBeVisible({ timeout: 40_000 });
  }
  expect(Number(ask('SELECT COUNT(*) FROM vouchers_used')) - before).toBeGreaterThanOrEqual(15);

  // Whoever got vouchers owns none of the files, and is in no chat.
  expect(Number(ask('SELECT COUNT(*) FROM vouchers_given'))).toBeGreaterThan(0);
  expect(ask('SELECT COUNT(*) FROM files WHERE paid = 1 AND owner_account IN (SELECT account_id FROM vouchers_given)')).toBe('0');
  expect(ask('SELECT COUNT(*) FROM group_participants WHERE account_id IN (SELECT account_id FROM vouchers_given)')).toBe('0');
  expect(ask('SELECT COUNT(*) FROM files WHERE paid = 1 AND owner_account NOT IN (SELECT account_id FROM chat_accounts)')).toBe('0');
  await (await settingsRow(alice, 'Hide my IP address from contacts')).tap();
});
