import { execFileSync } from 'node:child_process';
import { APP, expect, serial, test, type Phone } from './support/phones';
import { RELAY, adb, createAccount, inviteLink, openChat, send, startOver, text } from './support/haydn';
import { readWords, restoreFrom } from './support/restore';

// An account of an early test version that this one can't read. HAYDN_OLD_APK is a build from before 91131c7, HAYDN_NEW_APK the one to test.
const { HAYDN_OLD_APK: old, HAYDN_NEW_APK: now } = process.env;
const install = (phone: Phone, apk: string) => {
  adb(phone, 'shell', 'am', 'force-stop', APP);
  execFileSync('adb', ['-s', serial(phone), 'install', '-r', '-d', apk], { timeout: 180_000, stdio: 'ignore' });
};
const reopen = async (phone: Phone) => {
  adb(phone, 'shell', 'am', 'force-stop', APP);
  await phone.launchApp(APP);
};
async function saysOld(phone: Phone) {
  await expect(text(phone, /^An early test version of Haydn saved this account, and this version can’t read it\. Nothing was deleted\./)).toBeVisible({ timeout: 60_000 });
  await expect(text(phone, 'Restore with my 24 words')).toBeVisible();
  await expect(text(phone, 'Start over')).toBeVisible();
  await expect(text(phone, 'Try opening my account again')).not.toBeVisible();
}

test.skip(!old || !now, 'needs an old and a new build');
test.afterAll(({ phones: { alice, bob } }) => { if (now) for (const phone of [alice, bob]) install(phone, now); });

test('an account that this version cannot read is kept, can be restored with the words, or replaced by a new one', async ({ phones: { alice, bob } }) => {
  test.setTimeout(900_000);
  for (const phone of [alice, bob]) install(phone, old!);
  await startOver(alice, bob);
  await createAccount(alice, 'Alice');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await bob.screen.keyboard.hide();
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi from before' });
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await send(alice, 'Written before');
  const words = await readWords(alice);

  // It stays like that when the app is closed and opened, and an old build still opens the account.
  for (const phone of [alice, bob]) install(phone, now!);
  for (const phone of [alice, bob]) { await phone.launchApp(APP); await saysOld(phone); await reopen(phone); await saysOld(phone); }
  install(alice, old!);
  await alice.launchApp(APP);
  await openChat(alice, 'Bob');
  await expect(text(alice, 'Written before')).toBeVisible();
  install(alice, now!);
  await alice.launchApp(APP);
  await saysOld(alice);

  await restoreFrom(alice, 'Alice', words, RELAY, false, true, { open: false, by: 'Restore with my 24 words' });
  await text(bob, 'Start over').tap();
  await expect(text(bob, 'Start over with a new account?')).toBeVisible();
  await text(bob, 'Erase and start over').tap();
  await expect(text(bob, 'Create account')).toBeVisible({ timeout: 60_000 });
  await createAccount(bob, 'Bobby');

  // Both accounts work, also after the app was closed.
  for (const phone of [alice, bob]) { await reopen(phone); await expect(phone.screen.getByLabel('New chat')).toBeVisible({ timeout: 60_000 }); }
  await bob.screen.getByLabel('New chat').tap();
  await text(bob, 'Create one-time invite').tap();
  await alice.openUrl(await inviteLink(bob));
  await text(alice, /^Send request/).first().tap();
  await text(bob, /^Requests \(1\)/).tap({ timeout: 60_000 });
  await text(bob, 'Accept').tap();
  await send(bob, 'We both have an account again');
  await openChat(alice, 'Bobby');
  await expect(text(alice, 'We both have an account again')).toBeVisible({ timeout: 60_000 });
});
