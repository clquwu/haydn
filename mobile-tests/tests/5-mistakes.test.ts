import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, openTab, text } from './support/haydn';

// Needs an account on Alice's phone. Settings that are filled in wrongly, and the rows that only explain or check something.
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

async function find(phone: Phone, label: string | RegExp, tries = 9) {
  const row = text(phone, label).first();
  for (let i = 0; i < tries && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  await expect(row).toBeVisible();
  return row;
}

test('the settings explain who sees what, check the encryption and show the licenses', async ({ phones: { alice } }) => {
  test.setTimeout(150_000);
  await openTab(alice, 'You');
  await (await find(alice, 'Who can see what?')).tap();
  await wait(1);
  await alice.screen.swipe('up');
  await (await find(alice, /^About Haydn$/)).tap();
  await expect(await find(alice, /GNU AGPL 3.0/)).toBeVisible();
  await expect(await find(alice, /Never post your recovery words/)).toBeVisible();
  await expect(await find(alice, 'Report a security problem')).toBeVisible();
  await (await find(alice, 'Licenses of others’ work')).tap();
  await expect(text(alice, 'Licenses')).toBeVisible();
  await expect(text(alice, /Apache|MIT|BSD/).first()).toBeVisible();
  await text(alice, 'Close').tap();
  await (await find(alice, 'Device self-test')).tap();
  await alice.screen.swipe('up');
  await (await find(alice, 'Run device encryption self-test')).tap();
  await wait(5);
  await alice.screen.swipe('up');
  await expect(text(alice, /^PASS/).first()).toBeVisible();
});

test('wrong network addresses can’t be saved, and the sheet says what is wrong', async ({ phones: { alice } }) => {
  test.setTimeout(200_000);
  await openTab(alice, 'You');
  await (await find(alice, 'Network privacy & relay verification')).tap();
  const boxes = alice.screen.getByRole('textfield');
  await expect(text(alice, 'SOCKS5 proxy')).toBeVisible();
  // The last field is below the edge at first.
  await alice.screen.swipe('up');
  for (const [index, wrong, message] of [
    [0, 'not a proxy', 'Enter a host and port, like 127.0.0.1:9050.'],
    [0, '127.0.0.1:99999', 'Enter a host and port, like 127.0.0.1:9050.'],
    [1, 'https://gateway.example/path?x=1', 'Enter an HTTPS address without a path, query or login.'],
    [2, 'xyz', 'Each line needs 64 to 128 characters using only 0–9 and A–F.'],
  ] as const) {
    // The ones further down can be below the edge again.
    for (let i = 0; i < 4 && (await boxes.count()) <= index; i++) await alice.screen.swipe('up');
    await fill(boxes.nth(index), wrong);
    await alice.screen.keyboard.hide();
    await expect(text(alice, message)).toBeVisible();
    // A swipe while the keyboard still closes does nothing.
    await wait(1);
    await (await find(alice, 'Save network settings', 4)).tap();
    await wait(1);
    // Still open: nothing was saved.
    await expect(text(alice, message)).toBeVisible();
    await fill(boxes.nth(index), '');
    await alice.screen.keyboard.hide();
    await expect(text(alice, message)).not.toBeVisible();
    // It can have opened only now, and then the next field lies under it.
    await wait(1);
    await alice.screen.keyboard.hide();
    await wait(1);
  }
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
});

test('a key backup needs the same password twice, and the password can be shown', async ({ phones: { alice } }) => {
  test.setTimeout(200_000);
  adb(alice, 'shell', `am force-stop ${APP}; am start -n ${APP}/.MainActivity`);
  await wait(4);
  await openTab(alice, 'You');
  await (await find(alice, /^(Encrypted key|Key) backup$/)).tap();
  await find(alice, 'Confirm password');
  const boxes = alice.screen.getByRole('textfield');
  await fill(boxes.nth(0), 'correct horse battery');
  await alice.screen.keyboard.hide();
  await fill(boxes.nth(1), 'correct house');
  await alice.screen.keyboard.hide();
  await expect(text(alice, 'Passwords don’t match.')).toBeVisible();
  await (await find(alice, 'Export .haydn-backup')).tap();
  await wait(2);
  // Neither the question for the PIN nor Android's own screen for saving.
  await expect(text(alice, 'Export .haydn-backup')).toBeVisible();
  await expect(text(alice, 'correct horse battery')).not.toBeVisible();
  await alice.screen.getByLabel('Show password').first().tap();
  await expect(text(alice, 'correct horse battery')).toBeVisible();
  await alice.screen.getByLabel('Hide password').first().tap();
  await expect(text(alice, 'correct horse battery')).not.toBeVisible();
  await (await find(alice, 'Sync contact list now')).tap();
  await expect(text(alice, /contact list/i).first()).toBeVisible();
});
