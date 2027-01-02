import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { APP, expect, test } from './support/phones';
import { adb, fill, pushFile, setupStep, text } from './support/haydn';
import { emptyPhone } from './support/restore';

// Empties the app on Bob's phone and leaves it at the setup: run it last, or start over afterwards.
test('files that are no backup are refused before a password is of any use', async ({ phones: { bob } }) => {
  test.setTimeout(240_000);
  emptyPhone(bob);
  await bob.launchApp(APP);
  await setupStep(bob, 'I already have an account', 'Welcome back');
  const files: [string, string, RegExp][] = [
    ['large', 'x'.repeat(40_000), /too large/],
    ['notes', 'Only some notes.', /^Couldn’t unlock the backup/],
    ['passkey', '{"kdf":"passkey-prf-v1","saltHex":"00","ciphertextHex":"00"}', /^This backup needs a passkey/],
    ['empty', '', /^Couldn’t unlock the backup/],
  ];
  for (const [name, content, message] of files) {
    const local = join(tmpdir(), `${name}-test.haydn-backup`);
    writeFileSync(local, content);
    pushFile(bob, local, `/sdcard/Download/${name}-test.haydn-backup`);
    await text(bob, 'Import .haydn-backup file').tap();
    await text(bob, new RegExp(`^${name}-test`)).first().tap();
    await expect(text(bob, 'Unlock backup')).toBeVisible();
    await fill(bob.screen.getByRole('textfield').first(), 'any password at all');
    await bob.screen.keyboard.hide();
    await text(bob, 'Unlock backup').tap();
    await expect(text(bob, message).first()).toBeVisible();
    await text(bob, 'Cancel import').tap();
    await expect(text(bob, 'Import .haydn-backup file')).toBeVisible();
    await expect(text(bob, message)).not.toBeVisible();
    adb(bob, 'shell', `rm /sdcard/Download/${name}-test.haydn-backup`);
  }
});
