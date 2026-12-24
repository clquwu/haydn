import { APP, expect, test, type Phone } from './support/phones';
import { adb, lock, openChat, openTab, send, text, unlock } from './support/haydn';

// Needs the chat from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

/** How often Haydn alerted about messages since [since], by the phone's clock in seconds. Each time it posts this notification it does. */
const alerts = (phone: Phone, since: number) => adb(phone, 'shell', 'logcat -b events -v epoch -d').split('\n')
  .filter((line) => line.includes('notification_enqueue') && line.includes('channel=haydn_generic_alerts') && Number(line.trim().split(/\s+/)[0]) > since).length;

test('a message alerts once, also after unlocking, and the next one alerts again', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await openTab(bob, 'Chats');
  const began = Number(adb(bob, 'shell', 'date +%s'));
  lock(bob);
  try {
    await wait(3);
    await send(alice, `Alert one ${tag}`);
    await expect.poll(() => alerts(bob, began), { timeout: 30_000 }).toBe(1);
    await wait(10);
  } finally {
    await unlock(bob);
  }
  // Unlocked, Haydn can read the message. That is no news.
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await wait(25);
  expect(alerts(bob, began)).toBe(1);
  lock(bob);
  try {
    await wait(3);
    await send(alice, `Alert two ${tag}`);
    await expect.poll(() => alerts(bob, began), { timeout: 30_000 }).toBe(2);
    await wait(10);
  } finally {
    await unlock(bob);
  }
  await wait(15);
  expect(alerts(bob, began)).toBe(2);
  adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  await openChat(bob, 'Alice');
  for (const word of ['one', 'two']) await expect(text(bob, `Alert ${word} ${tag}`)).toHaveCount(1);
});
