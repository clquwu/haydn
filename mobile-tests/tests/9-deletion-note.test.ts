import { execFileSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { join } from 'node:path';
import { expect, test, type Phone } from './support/phones';
import { enterPin, openTab, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts. Deletes Bob's account.
const relayDb = (dir: string) => join(__dirname, '../.run', dir, 'haydn_relay_meta.sqlite');

function noteCount(dir: string): number {
  const path = relayDb(dir);
  if (!existsSync(path)) return 0;
  const out = execFileSync(
    'python3',
    ['-c', 'import sqlite3, sys; c = sqlite3.connect(f"file:{sys.argv[1]}?mode=ro", uri=True); print(c.execute("SELECT COUNT(*) FROM deletion_notes").fetchone()[0])', path],
    { encoding: 'utf8' },
  ).trim();
  return Number(out);
}

async function tap(phone: Phone, label: string | RegExp) {
  const found = text(phone, label).first();
  for (let i = 0; i < 8 && !(await found.isVisible()); i++) await phone.screen.swipe('up');
  await found.tap();
}

test('a single server with a signed deletion note closes the contact chat', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const before = noteCount('relay-data');
  await openTab(bob, 'You');
  await tap(bob, 'Delete account');
  await expect(text(bob, 'What stays')).toBeVisible();
  await tap(bob, 'Delete my account');
  await expect(text(bob, 'Delete your account?')).toBeVisible();
  await text(bob, 'Delete for good').tap();
  await enterPin(bob, () => text(bob, /^(Deleting your account|Create account)$/).first().isVisible());
  await expect(text(bob, 'Create account')).toBeVisible({ timeout: 120_000 });

  expect(noteCount('relay-data')).toBeGreaterThanOrEqual(before + 1);

  await openTab(alice, 'Chats');
  await text(alice, 'Bob').first().tap();
  await expect(text(alice, 'This person deleted their account.').first()).toBeVisible({ timeout: 90_000 });
  await expect(alice.screen.getByLabel('Attach photo or file')).not.toBeVisible();
});
