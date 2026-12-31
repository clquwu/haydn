import { APP, expect, test, type Phone } from './support/phones';
import { adb, createAccount, enterPin, field, fill, inviteLink, openChat, openTab, RELAY, send, setupStep, startOver, text, useServers } from './support/haydn';
import { backUp, emptyPhone, readWords, restoreFrom } from './support/restore';

/*
 * Whoever has the 24 words, or a backup file and its password, can use them on any phone. So a phone without a screen lock can
 * restore too, and Haydn doesn't ask for one. Alice's phone has none after the first test and gets its PIN back at the end.
 * Empties both phones.
 */
test.describe.configure({ mode: 'serial' });
const tag = Date.now().toString(36).slice(-4);
const password = 'correct horse battery';
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
let file = '';

const keysNeedLock = (phone: Phone) => {
  const sdk = Number(adb(phone, 'shell', 'getprop ro.build.version.sdk'));
  return sdk >= 31 && sdk <= 34;
};
async function find(phone: Phone, label: string | RegExp) {
  const row = text(phone, label).first();
  for (let i = 0; i < 9 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  await expect(row).toBeVisible();
  return row;
}
async function everythingIsBack(alice: Phone, how: string) {
  await openTab(alice, 'Chats');
  await text(alice, 'Bob').first().tap({ timeout: 90_000 });
  await expect(text(alice, `Before ${tag}`)).toBeVisible({ timeout: 90_000 });
  console.log(`${how}: the chat and its messages are back`);
}

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.afterAll(({ phones: { alice, bob } }) => {
  if (file) adb(alice, 'shell', `rm -f '/sdcard/Download/${file}'`);
  if (adb(alice, 'shell', 'locksettings verify --old 1234 2>&1 || true').includes('success')) return;
  adb(alice, 'shell', 'locksettings set-pin 1234');
  return startOver(alice, bob);
});

test('a new account says from the start that it is encrypted', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await createAccount(alice, 'Alice');
  await openTab(alice, 'You');
  await (await find(alice, 'Who can see what?')).tap();
  for (let i = 0; i < 3; i++) {
    await expect(text(alice, /\bPreview\b|aren.t encrypted/)).toHaveCount(0);
    await alice.screen.swipe('up');
  }
  await openTab(alice, 'Chats');
  await openTab(alice, 'You');
  await find(alice, 'Encrypted key backup');
  await createAccount(bob, 'Bob');
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await bob.screen.keyboard.hide();
  await text(bob, 'Send private request').tap({ timeout: 30_000 });
  await text(alice, 'Requests (1)').tap({ timeout: 45_000 });
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await send(alice, `Before ${tag}`);
  await expect(text(bob, `Before ${tag}`)).toBeVisible({ timeout: 45_000 });
});

test('the 24 words restore the account on a phone without a screen lock', async ({ phones: { alice } }) => {
  test.skip(keysNeedLock(alice), 'Android 12 to 14 can’t');
  test.setTimeout(600_000);
  await backUp(alice);
  const words = await readWords(alice);
  // Only a phone with a lock may write the file.
  await alice.terminateApp(APP);
  await alice.launchApp(APP);
  await openTab(alice, 'You');
  const files = () => adb(alice, 'shell', 'ls /sdcard/Download').split('\n').map((name) => name.trim()).filter((name) => name.startsWith('haydn-account'));
  const before = files();
  await (await find(alice, 'Encrypted key backup')).tap();
  await find(alice, 'Export .haydn-backup');
  const fields = alice.screen.getByRole('textfield');
  await fill(fields.nth((await fields.count()) - 2), password);
  await alice.screen.keyboard.hide();
  await fill(fields.last(), password);
  await alice.screen.keyboard.hide();
  await (await find(alice, 'Export .haydn-backup')).tap();
  await enterPin(alice, () => text(alice, /^save$/i).isVisible());
  await text(alice, /^save$/i).tap();
  await expect.poll(() => files().length).toBe(before.length + 1);
  file = files().find((name) => !before.includes(name))!;
  // The contact list is saved up to 50 s after a change.
  await wait(75);

  adb(alice, 'shell', 'locksettings clear --old 1234');
  emptyPhone(alice);
  await restoreFrom(alice, 'Alice', words, RELAY);
  await everythingIsBack(alice, 'With the 24 words');
  // This doesn't ask for a lock either.
  await backUp(alice);
});

test('a backup file does the same', async ({ phones: { alice } }) => {
  test.skip(keysNeedLock(alice), 'Android 12 to 14 can’t');
  test.setTimeout(400_000);
  emptyPhone(alice);
  await alice.launchApp(APP);
  await useServers(alice, RELAY);
  await setupStep(alice, 'I already have an account', 'Welcome back');
  await (await find(alice, 'Import .haydn-backup file')).tap();
  await text(alice, file).last().tap({ timeout: 30_000 });
  await expect(text(alice, 'Unlock backup')).toBeVisible({ timeout: 30_000 });
  await fill(alice.screen.getByRole('textfield').last(), password);
  await alice.screen.keyboard.hide();
  await text(alice, 'Unlock backup').tap();
  await expect(text(alice, 'Backup unlocked.')).toBeVisible({ timeout: 40_000 });
  await setupStep(alice, 'Continue', 'Almost there');
  await expect.poll(() => field(alice, 0).getText()).toContain('Alice');
  await (await find(alice, 'Restore Haydn account')).tap();
  // Without a screen lock there is nothing to lock Haydn with, so the chats come right away.
  await expect(alice.screen.getByLabel('New chat')).toBeVisible({ timeout: 40_000 });
  await everythingIsBack(alice, 'With the file');
});
