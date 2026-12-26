import { APP, expect, test, type Phone } from './support/phones';
import { adb, createAccount, enterPin, openTab, startOver, text } from './support/haydn';

// Starts over with a new account, and gives Bob's phone a fingerprint. Taking it away again resets the phone's screen lock, so the account goes too.
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const fingers = (phone: Phone) => Number(/"count":(\d+)/.exec(adb(phone, 'shell', 'dumpsys fingerprint'))?.[1] ?? 0);
const touch = async (phone: Phone, finger: number) => {
  adb(phone, 'emu', 'finger', 'touch', String(finger));
  await wait(0.4);
  adb(phone, 'emu', 'finger', 'remove');
  await wait(0.8);
};

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.afterAll(({ phones: { alice, bob } }) => {
  adb(bob, 'shell', 'locksettings clear --old 1234; locksettings set-pin 1234');
  // Android 9 only removes the finger in its settings.
  if (Number(adb(bob, 'shell', 'getprop ro.build.version.sdk')) > 29) expect(fingers(bob)).toBe(0);
  return startOver(alice, bob);
});

async function addFinger(phone: Phone) {
  // The settings of Android 13 crash on the way in that the others have.
  const way = adb(phone, 'shell', 'getprop ro.build.version.sdk').trim() === '33' ? 'BIOMETRIC' : 'FINGERPRINT';
  // Not where the settings were left.
  adb(phone, 'shell', `am force-stop com.android.settings; am start -a android.settings.${way}_ENROLL`);
  await wait(3);
  for (let i = 0; i < 45 && fingers(phone) === 0; i++) {
    if (/ConfirmLock|Credential/.test(adb(phone, 'shell', 'dumpsys window | grep mCurrentFocus'))) {
      adb(phone, 'shell', 'input text 1234; input keyevent KEYCODE_ENTER');
      await wait(2);
      continue;
    }
    // Android 10 asks for a new PIN first.
    const kind = text(phone, 'Fingerprint + PIN');
    if (await kind.isVisible()) { await kind.tap(); await wait(2); }
    if (/ChooseLockPassword/.test(adb(phone, 'shell', 'dumpsys window | grep mCurrentFocus'))) {
      adb(phone, 'shell', 'for i in 1 2; do input text 1234; input keyevent KEYCODE_ENTER; sleep 2; done');
      continue;
    }
    const go = text(phone, /^(More|I agree|Agree|Next|Start|Continue)$/i).first();
    if (await go.isVisible()) { await go.tap(); await wait(1); } else await touch(phone, 1);
  }
  expect(fingers(phone)).toBe(1);
  adb(phone, 'shell', 'input keyevent KEYCODE_HOME');
}

test('Haydn opens with the fingerprint, and not with another one', async ({ phones: { bob } }) => {
  test.setTimeout(300_000);
  await createAccount(bob, 'Bob');
  await addFinger(bob);
  const open = () => adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  const inside = () => bob.screen.getByLabel('New chat').or(text(bob, 'My card')).first().isVisible();
  open();
  await openTab(bob, 'You');
  const row = text(bob, 'Screen lock for Haydn').first();
  for (let i = 0; i < 8 && !(await row.isVisible()); i++) await bob.screen.swipe('up');
  await row.tap();
  await wait(2);
  // Turning it on asks once.
  for (let i = 0; i < 5 && !(await row.isVisible()); i++) await touch(bob, 1);
  await expect(row).toBeVisible();
  await openTab(bob, 'Chats');

  for (const [why, away] of [['after 35 seconds', 35], ['after Haydn was closed', 0]] as const) {
    if (away) adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
    else adb(bob, 'shell', 'am', 'force-stop', APP);
    await wait(away);
    open();
    await wait(4);
    expect(await inside(), why).toBe(false);
    await touch(bob, 2);
    await wait(1);
    expect(await inside(), `${why}, with another finger`).toBe(false);
    await touch(bob, 1);
    await expect(bob.screen.getByLabel('New chat')).toBeVisible();
  }
  // The PIN still works instead.
  adb(bob, 'shell', 'am', 'force-stop', APP);
  open();
  await wait(4);
  const usePin = text(bob, /^Use PIN$/i).first();
  if (await usePin.isVisible()) await usePin.tap();
  await enterPin(bob, () => bob.screen.getByLabel('New chat').isVisible());
});
