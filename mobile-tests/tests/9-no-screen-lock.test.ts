import { APP, expect, test } from './support/phones';
import { adb, createAccount, inviteLink, openChat, openTab, send, startOver, text } from './support/haydn';
import { readWords } from './support/restore';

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
