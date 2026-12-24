import { execFileSync } from 'node:child_process';
import { serial, expect, test, type Phone } from './support/phones';
import { adb, fill, openChat, openTab, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.

/** From 0 for a black screen to 255 for a white one. */
function brightness(phone: Phone) {
  // Width, height, format and color space, and then four bytes for each point.
  const raw = execFileSync('adb', ['-s', serial(phone), 'exec-out', 'screencap'], { maxBuffer: 64 * 1024 * 1024, timeout: 20_000 });
  let [sum, points] = [0, 0];
  for (let at = 16; at + 3 < raw.length; at += 4 * 997) {
    sum += (raw[at] + raw[at + 1] + raw[at + 2]) / 3;
    points++;
  }
  return sum / points;
}

const setDark = (phone: Phone, dark: boolean) => adb(phone, 'shell', 'cmd', 'uimode', 'night', dark ? 'yes' : 'no');
const turn = (phone: Phone, sideways: boolean) => {
  adb(phone, 'shell', 'settings', 'put', 'system', 'accelerometer_rotation', '0');
  adb(phone, 'shell', 'settings', 'put', 'system', 'user_rotation', sideways ? '1' : '0');
};

// The tests after this one run with one light and one dark phone.
test.afterAll(({ phones: { alice, bob } }) => {
  turn(alice, false);
  setDark(alice, false);
  setDark(bob, true);
});

test('Haydn is light or dark like the phone, and changes while it is open', async ({ phones: { alice } }) => {
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  const composer = alice.screen.getByRole('textfield').last();
  await fill(composer, 'Not sent yet');
  await alice.screen.keyboard.hide();
  for (const dark of [false, true, false]) {
    setDark(alice, dark);
    if (dark) await expect.poll(() => brightness(alice)).toBeLessThan(80);
    else await expect.poll(() => brightness(alice)).toBeGreaterThan(175);
    await expect.poll(() => composer.getText()).toContain('Not sent yet');
  }
});

test('turning the phone keeps the chat and what was typed', async ({ phones: { alice } }) => {
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  const composer = alice.screen.getByRole('textfield').last();
  await fill(composer, 'Still not sent');
  await alice.screen.keyboard.hide();
  for (const sideways of [true, false]) {
    turn(alice, sideways);
    await new Promise((done) => setTimeout(done, 1_500));
    await expect(text(alice, 'Bob').first()).toBeVisible();
    await expect.poll(() => composer.getText()).toContain('Still not sent');
  }
  await fill(composer, '');
});
