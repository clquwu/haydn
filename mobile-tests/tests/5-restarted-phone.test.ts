import { APP, expect, test, type Phone } from './support/phones';
import { adb, notifications, openChat, openTab, send, text, unlock } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

test('a caller who waits for nobody sees the call end by itself', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  await openTab(bob, 'Chats');
  await openChat(alice, 'Bob');
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Audio call').tap();
  await expect(bob.screen.getByLabel('Answer with audio')).toBeVisible();
  await expect(alice.screen.getByLabel('End call')).not.toBeVisible({ timeout: 90_000 });
  await expect(alice.screen.getByLabel('Audio call')).toBeVisible();
  await expect(bob.screen.getByLabel('Answer with audio')).not.toBeVisible();
  await openChat(bob, 'Alice');
  await expect(text(bob, /^Missed audio call/).last()).toBeVisible();
});

test('after the phone is restarted, messages arrive without opening Haydn', async ({ phones: { alice, bob } }) => {
  test.setTimeout(400_000);
  adb(bob, 'reboot');
  await wait(15);
  adb(bob, 'wait-for-device');
  await expect.poll(() => { try { return adb(bob, 'shell', 'getprop sys.boot_completed').trim(); } catch { return ''; } }, { timeout: 200_000 }).toBe('1');
  await wait(15);
  await unlock(bob);
  // Android tells the apps about the start a while after the first unlock.
  await expect.poll(() => adb(bob, 'shell', `pidof ${APP} || true`).trim(), { timeout: 120_000 }).not.toBe('');
  await wait(20);
  await openChat(alice, 'Bob');
  await send(alice, `After the restart ${tag}`);
  await expect.poll(() => notifications(bob), { timeout: 60_000 }).toMatch(/You may have new messages|Alice/);
  adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  await openChat(bob, 'Alice');
  await expect(text(bob, `After the restart ${tag}`)).toBeVisible();
});
