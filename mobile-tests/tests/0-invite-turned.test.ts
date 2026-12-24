import { APP, expect, test, type Phone } from './support/phones';
import { adb, createAccount, enterPin, fill, inviteLink, openTab, startOver, text } from './support/haydn';

// Starts over with two new accounts.
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
async function turnAround(phone: Phone) {
  for (const turned of [1, 0]) {
    adb(phone, 'shell', `settings put system accelerometer_rotation 0; settings put system user_rotation ${turned}`);
    await wait(1.5);
  }
}
async function toggleLock(phone: Phone) {
  await openTab(phone, 'You');
  const row = text(phone, 'Screen lock for Haydn').first();
  for (let i = 0; i < 8 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  await row.tap();
  await wait(2);
  await enterPin(phone, () => row.isVisible());
}

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));

test('an open invite and its hello stay while the phone is turned, and only the invite after the lock', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await createAccount(alice, 'Alice');
  await createAccount(bob, 'Bob');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  const link = await inviteLink(alice);
  await toggleLock(bob);
  await openTab(bob, 'Chats');
  await bob.openUrl(link);
  const send = text(bob, /^Send (private )?request$/);
  await expect(send).toBeVisible();
  const [invite, hello] = [bob.screen.getByRole('textfield').first(), bob.screen.getByRole('textfield').last()];
  await fill(hello, 'My own hello');
  await bob.screen.keyboard.hide();
  await turnAround(bob);
  await expect.poll(() => hello.getText()).toContain('My own hello');
  await expect.poll(() => invite.getText()).toContain('haydn');

  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await wait(35);
  adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  await enterPin(bob, async () => await send.isVisible() || await bob.screen.getByLabel('New chat').isVisible());
  await expect(send).toBeVisible();
  await expect.poll(() => invite.getText()).toContain('haydn');
  expect(await hello.getText()).not.toContain('My own hello');
  await fill(hello, 'Second hello');
  await bob.screen.keyboard.hide();
  await send.tap();
  await text(alice, 'Requests (1)').tap({ timeout: 60_000 });
  await expect(text(alice, 'Second hello')).toHaveCount(1);
  await text(alice, 'Accept').tap();
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 45_000 });
  await toggleLock(bob);
});
