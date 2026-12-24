import { APP, expect, test, type Phone } from './support/phones';
import { adb, lock, notifications, openChat, openTab, send, text, unlock } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts, and `turnserver`. Android's deep sleep, as on a phone that has lain still for an hour.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const asleep = (phone: Phone) => adb(phone, 'shell', 'dumpsys deviceidle get deep').trim();

function wakeUp(phone: Phone) {
  adb(phone, 'shell', 'dumpsys deviceidle unforce; dumpsys battery reset; am set-standby-bucket chat.haydn.app active');
}
test.afterAll(({ phones: { bob } }) => wakeUp(bob));

test('messages and calls reach a phone in deep sleep', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await openChat(alice, 'Bob');
  await openTab(bob, 'Chats');
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  lock(bob);
  try {
    adb(bob, 'shell', 'dumpsys battery unplug; dumpsys deviceidle force-idle');
    expect(asleep(bob)).toBe('IDLE');
    // Longer than the connection it already had could go on by itself.
    await wait(75);
    expect(asleep(bob)).toBe('IDLE');
    await send(alice, `While asleep ${tag}`);
    const sent = Date.now();
    await expect.poll(() => notifications(bob), { timeout: 60_000 }).toContain('You may have new messages');
    console.log(`alerted after ${Math.round((Date.now() - sent) / 1_000)} s`);
    expect(asleep(bob)).toBe('IDLE');
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Audio call').tap();
    await expect.poll(() => notifications(bob), { timeout: 30_000 }).toContain('Incoming call');
    await alice.screen.getByLabel('End call').tap();
  } finally {
    wakeUp(bob);
    await unlock(bob);
  }
  adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  await openChat(bob, 'Alice');
  await expect(text(bob, `While asleep ${tag}`)).toHaveCount(1);
});
