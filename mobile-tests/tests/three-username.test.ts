import { execFileSync } from 'node:child_process';
import { join } from 'node:path';
import { APP, expect } from './support/phones';
import { adb, createAccount, fill, openTab, text } from './support/haydn';
import { readWords, restoreFrom } from './support/restore';
import { startOver, test } from './support/three';

startOver();

const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const signedAt = () => execFileSync('sqlite3', [join(__dirname, '../.run/relay-data/haydn_relay_meta.sqlite'), 'SELECT handle, updated_at_ms FROM handles'], { encoding: 'utf8' }).trim();

test('two phones of one account do not keep signing its username again', async ({ phones: { alice }, carol }) => {
  test.setTimeout(700_000);
  const username = `both_${Date.now().toString(36).slice(-4)}`;
  await createAccount(alice, 'Alice');
  await openTab(alice, 'You');
  await text(alice, 'Username').first().tap();
  await fill(alice.screen.getByRole('textfield').last(), username);
  await alice.screen.keyboard.hide();
  await text(alice, /^(Publish|Update) username$/).tap();
  await expect(text(alice, `Active: @${username}`).first()).toBeVisible();
  const words = await readWords(alice);
  await wait(15);
  await restoreFrom(carol, 'Alice', words, RELAY, false, false);
  await openTab(carol, 'You');
  await expect(text(carol, new RegExp(`@${username}`)).first()).toBeVisible({ timeout: 90_000 });
  // The new phone may sign it once.
  await wait(45);
  const before = signedAt();
  expect(before).toContain(username);
  // A phone that hasn't heard of the other one yet may sign it once more, but it has to end there.
  const seen = [before];
  for (let i = 0; i < 4; i++) {
    for (const [name, phone] of [['first', alice], ['new', carol]] as const) {
      adb(phone, 'shell', 'am', 'force-stop', APP);
      await phone.launchApp(APP);
      await wait(35);
      if (signedAt() !== seen.at(-1)) { seen.push(signedAt()); console.log(`signed again, seen in 35 s after start ${i + 1} of the ${name} phone`); }
    }
    if (i === 1) seen.splice(0, seen.length, signedAt());
  }
  expect(seen).toHaveLength(1);
});
