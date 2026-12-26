import { APP, expect, test, type Phone } from './support/phones';
import { adb, createAccount, inviteLink, openChat, openTab, RELAY, send, startOver, text } from './support/haydn';
import { readWords, restoreFrom } from './support/restore';

// Starts over with new accounts. Bob's phone has no PIN at first, and gets its usual one again.
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

test.beforeAll(async ({ phones: { alice, bob } }) => {
  adb(bob, 'shell', 'locksettings clear --old 1234');
  await startOver(alice, bob);
});
test.afterAll(({ phones: { alice, bob } }) => {
  if (adb(bob, 'shell', 'locksettings verify --old 1234 2>&1 || true').includes('success')) return;
  adb(bob, 'shell', 'locksettings set-pin 1234');
  return startOver(alice, bob);
});

test('Haydn works on a phone without a screen lock, says what needs one, and keeps the account when it gets one', async ({ phones: { alice, bob } }) => {
  test.skip(keysNeedLock(bob), 'Android 12 to 14 can’t');
  test.setTimeout(400_000);
  await createAccount(alice, 'Alice');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await bob.screen.keyboard.hide();
  await createAccount(bob, 'Bob', { hello: 'No PIN here' });
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await send(bob, 'Without a PIN');
  await expect(text(alice, 'Without a PIN')).toBeVisible();

  // The words are only shown to whoever can unlock the phone.
  await openTab(bob, 'You');
  await text(bob, 'Save your 24 recovery words').tap();
  await expect(text(bob, 'Set up screen lock')).toBeVisible();
  await text(bob, 'Cancel').tap();
  await expect(text(bob, 'Reveal all')).not.toBeVisible();
  // The app lock can't be turned on either.
  const row = text(bob, 'Screen lock for Haydn').first();
  for (let i = 0; i < 7 && !(await row.isVisible()); i++) await bob.screen.swipe('up');
  await row.tap();
  await expect(text(bob, /set up a (fingerprint|screen lock|PIN)|screen lock/i).nth(1)).toBeVisible();

  adb(bob, 'shell', 'locksettings set-pin 1234');
  adb(bob, 'shell', `am force-stop ${APP}; am start -n ${APP}/.MainActivity`);
  await wait(4);
  await openChat(bob, 'Alice');
  await expect(text(bob, 'Without a PIN')).toBeVisible();
  await send(bob, 'With a PIN');
  await expect(text(alice, 'With a PIN')).toBeVisible();
  expect((await readWords(bob)).split(' ')).toHaveLength(24);
});

/** Android 12 to 14 make no protected keys without a screen lock, and erase them when it is removed. */
function keysNeedLock(phone: Phone) {
  const sdk = Number(adb(phone, 'shell', 'getprop ro.build.version.sdk'));
  return sdk >= 31 && sdk <= 34;
}

test('Android 12 to 14: Haydn asks for a screen lock first, and says what to do when it was removed', async ({ phones: { alice, bob } }) => {
  test.skip(!keysNeedLock(bob), 'Other versions keep the key');
  test.setTimeout(500_000);
  const open = async () => { adb(bob, 'shell', `am force-stop ${APP}; am start -n ${APP}/.MainActivity`); await wait(4); };
  const setUp = text(bob, 'Set up screen lock');
  await expect(text(bob, /^Set up a screen lock on this phone first/)).toBeVisible();
  await expect(text(bob, 'Create account')).not.toBeVisible();
  await setUp.tap();
  await expect.poll(() => adb(bob, 'shell', 'dumpsys window | grep mCurrentFocus')).toContain('com.android.settings');
  adb(bob, 'shell', 'locksettings set-pin 1234');
  // Without starting Haydn again.
  adb(bob, 'shell', `am force-stop com.android.settings; am start -n ${APP}/.MainActivity`);
  await expect(text(bob, 'Create account')).toBeVisible();
  await expect(setUp).not.toBeVisible();

  await createAccount(alice, 'Alice');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await bob.screen.keyboard.hide();
  await createAccount(bob, 'Bob', { hello: 'With a PIN now' });
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await send(bob, 'Before the change');
  await expect(text(alice, 'Before the change')).toBeVisible();
  const words = await readWords(bob);

  // Another PIN is no problem.
  adb(bob, 'shell', 'locksettings set-pin --old 1234 5678');
  await open();
  await openChat(bob, 'Alice');
  await expect(text(bob, 'Before the change')).toBeVisible();

  // No lock at all is.
  adb(bob, 'shell', 'locksettings clear --old 5678');
  await open();
  await expect(text(bob, /^Android erased Haydn’s key/)).toBeVisible();
  adb(bob, 'shell', 'locksettings set-pin 1234');
  await open();
  await expect(text(bob, /restore with your 24 recovery words/)).toBeVisible();
  await restoreFrom(bob, 'Bob', words, RELAY, false, true, { open: false });
  await expect(text(bob, 'Alice').first()).toBeVisible();

  // And everything can be saved again.
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await text(bob, /^Send (private )?request$/).tap();
  await text(alice, /^(Requests \(1\)|1 contact request)$/).first().tap({ timeout: 60_000 });
  await text(alice, 'Accept').tap();
  await expect(text(alice, 'Only people in this chat can read messages')).toBeVisible();
  await send(alice, 'After the new key');
  await openTab(bob, 'Chats');
  await text(bob, 'After the new key').first().tap({ timeout: 60_000 });
  await send(bob, 'It works again');
  await expect(text(alice, 'It works again')).toBeVisible();
  await open();
  await openChat(bob, 'Alice');
  await expect(text(bob, 'It works again')).toBeVisible();
});
