import { existsSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { join } from 'node:path';
import { APP, expect, test } from './support/phones';
import { adb, openChat, openTab, send, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts. The SDK looks for at most 256 missing messages, so with more than that a chat has to
// go on without them. Takes about 8 minutes.
const LOST = 270;
const tag = Date.now().toString(36).slice(-4);
const relayDbs = ['relay-data', 'relay2-data']
  .map((dir) => join(__dirname, '../.run', dir, 'coppice_replica.sqlite'))
  .filter((path) => existsSync(path));
const server = (db: string, question: string) =>
  execFileSync('sqlite3', ['-cmd', '.timeout 5000', db, question], { encoding: 'utf8' }).trim();

test('a chat goes on after the server lost more messages than the SDK looks for', async ({ phones: { alice, bob } }) => {
  test.setTimeout(1_500_000);
  for (const [phone, other] of [[alice, 'Bob'], [bob, 'Alice']] as const) { await openTab(phone, 'Chats'); await openChat(phone, other); }
  await send(alice, `Before ${tag}`);
  await expect(text(bob, `Before ${tag}`)).toBeVisible();
  adb(bob, 'shell', 'am', 'force-stop', APP);

  const lasts = relayDbs.map((db) => ({ db, last: Number(server(db, 'SELECT max(sequence) FROM replica_mail') || '0') }));
  for (let i = 1; i <= LOST; i++) await send(alice, `Lost ${i} ${tag}`);
  for (const { db, last } of lasts) {
    const count = () => Number(server(db, `SELECT count(*) FROM replica_mail WHERE sequence > ${last}`));
    await expect.poll(count, { timeout: 120_000 }).toBeGreaterThanOrEqual(LOST);
    const ids = `(SELECT id FROM replica_mail WHERE sequence > ${last})`;
    server(db, ['objects', 'indexes', 'gossip', 'mail'].map((t) => `DELETE FROM replica_${t} WHERE id IN ${ids};`).join(' '));
    expect(count()).toBe(0);
  }

  await send(alice, `After ${tag}`);
  await bob.launchApp(APP);
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await expect(text(bob, `After ${tag}`)).toBeVisible({ timeout: 90_000 });
  await expect(text(bob, new RegExp(`^Lost \\d+ ${tag}`))).toHaveCount(0);
  // And in both directions from now on.
  await send(bob, `Answer ${tag}`);
  await expect(text(alice, `Answer ${tag}`)).toBeVisible({ timeout: 60_000 });
  await send(alice, `Next ${tag}`);
  await expect(text(bob, `Next ${tag}`)).toBeVisible({ timeout: 60_000 });
});
