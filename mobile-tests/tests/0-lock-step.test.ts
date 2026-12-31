import { APP, expect, test, type Phone } from './support/phones';
import { adb, enterPin, field, fill, openTab, RELAY, setupStep, settingsRow, startOver, text, useServers } from './support/haydn';
import { emptyPhone, readWords } from './support/restore';

/* At the end of the setup, Haydn asks whether it should have a lock of its own. Empties both phones, which have a PIN. */
test.describe.configure({ mode: 'serial' });
const question = (phone: Phone) => text(phone, 'Lock Haydn too?');
const chats = (phone: Phone) => phone.screen.getByLabel('New chat');
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const asksForPin = (phone: Phone) =>
  /ConfirmLock|ConfirmDeviceCredential|BiometricPrompt|Credential/.test(adb(phone, 'shell', 'dumpsys window | grep mCurrentFocus'));

async function upToTheStep(phone: Phone, name: string) {
  await useServers(phone, RELAY);
  await setupStep(phone, 'Create account', 'What’s your name?');
  await fill(field(phone, 0), name);
  await setupStep(phone, 'Continue', 'Choose a username');
  await setupStep(phone, 'Skip', 'Got an invite?');
  await text(phone, 'Finish').tap();
  await expect(question(phone)).toBeVisible({ timeout: 40_000 });
}

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));

test('a new account can lock Haydn right away, and then it asks after each start', async ({ phones: { alice } }) => {
  test.setTimeout(240_000);
  await upToTheStep(alice, 'Alice');
  await text(alice, 'Use fingerprint or PIN').tap();
  await expect.poll(() => asksForPin(alice), { timeout: 15_000 }).toBe(true);
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
  await wait(2);
  if (asksForPin(alice)) adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
  await expect.poll(() => asksForPin(alice)).toBe(false);
  // Changing one's mind while Android asks isn't an answer.
  await expect(question(alice)).toBeVisible();
  await text(alice, 'Use fingerprint or PIN').tap();
  await enterPin(alice, () => chats(alice).isVisible());
  await wait(3);
  expect(asksForPin(alice)).toBe(false);
  await expect(chats(alice)).toBeVisible();
  adb(alice, 'shell', `am force-stop ${APP}; am start -n ${APP}/.MainActivity`);
  await expect.poll(() => asksForPin(alice), { timeout: 20_000 }).toBe(true);
  await expect(chats(alice)).not.toBeVisible();
  await enterPin(alice, () => chats(alice).isVisible());
  await openTab(alice, 'You');
  await expect(await settingsRow(alice, 'Screen lock for Haydn')).toBeVisible();
});

test('closing Haydn during the question counts as an answer', async ({ phones: { bob } }) => {
  test.setTimeout(180_000);
  await upToTheStep(bob, 'Bob');
  adb(bob, 'shell', `am force-stop ${APP}; am start -n ${APP}/.MainActivity`);
  await expect(chats(bob)).toBeVisible({ timeout: 30_000 });
  await wait(3);
  await expect(question(bob)).not.toBeVisible();
  expect(asksForPin(bob)).toBe(false);
});

test('it asks after a restore too, and the Back key means not now', async ({ phones: { bob } }) => {
  test.setTimeout(400_000);
  const words = await readWords(bob);
  await wait(75);
  emptyPhone(bob);
  await bob.launchApp(APP);
  await useServers(bob, RELAY);
  await setupStep(bob, 'I already have an account', 'Welcome back');
  await fill(bob.screen.getByRole('textfield').last(), words);
  await setupStep(bob, 'Continue', 'Almost there');
  await fill(field(bob, 0), 'Bob');
  await bob.screen.keyboard.hide();
  await text(bob, 'Restore Haydn account').scrollIntoViewIfNeeded();
  await text(bob, 'Restore Haydn account').tap();
  await expect(question(bob)).toBeVisible({ timeout: 60_000 });
  adb(bob, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(chats(bob)).toBeVisible();
  adb(bob, 'shell', `am force-stop ${APP}; am start -n ${APP}/.MainActivity`);
  await expect(chats(bob)).toBeVisible({ timeout: 30_000 });
  expect(asksForPin(bob)).toBe(false);
});
