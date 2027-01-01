import { talks } from './support/calls';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, allow, notifications, openChat, openTab, send, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts. What happens when somebody says no to Android's questions.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const refuse = (phone: Phone) => text(phone, /^Don.t allow$/i);

function takeAway(phone: Phone, ...permissions: string[]) {
  for (const permission of permissions) {
    adb(phone, 'shell', `pm revoke ${APP} android.permission.${permission}`);
    adb(phone, 'shell', `pm clear-permission-flags ${APP} android.permission.${permission} user-set user-fixed`);
  }
  adb(phone, 'shell', `am force-stop ${APP}; am start -n ${APP}/.MainActivity`);
}
test.afterAll(({ phones: { alice, bob } }) => { allow(alice); allow(bob); });

test('without the microphone, Haydn says how to allow it, and then it records', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  takeAway(alice, 'RECORD_AUDIO');
  await wait(4);
  await openChat(alice, 'Bob');
  await alice.screen.keyboard.hide();
  const record = alice.screen.getByLabel('Record a voice note');
  await record.tap();
  await refuse(alice).tap();
  await expect(record).toBeVisible();
  await wait(4);
  await record.tap();
  await refuse(alice).tap();
  await expect(text(alice, 'Allow the microphone?')).toBeVisible();
  await text(alice, 'Open settings').tap();
  await expect(text(alice, 'Permissions')).toBeVisible();
  allow(alice);
  adb(alice, 'shell', `am start -n ${APP}/.MainActivity`);
  await wait(3);
  await openChat(alice, 'Bob');
  await send(alice, `Voice after all ${tag}`);
  await alice.screen.keyboard.hide();
  await record.tap();
  await expect(text(alice, /^Recording · ([2-9]|\d\d)s/)).toBeVisible({ timeout: 20_000 });
  await alice.screen.getByLabel('Send voice note').tap();
  await openChat(bob, 'Alice');
  await expect(bob.screen.getByLabel('Play voice note').last()).toBeVisible();
});

test('without the microphone or camera no call starts and nobody rings', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(bob, 'Chats');
  takeAway(alice, 'RECORD_AUDIO', 'CAMERA');
  await wait(4);
  await openChat(alice, 'Bob');
  await alice.screen.keyboard.hide();
  for (const kind of ['Audio call', 'Video call']) {
    await alice.screen.getByLabel(kind).tap();
    for (let i = 0; i < 2; i++) {
      await wait(1.5);
      if (await refuse(alice).isVisible()) await refuse(alice).tap();
    }
    await wait(6);
    await expect(alice.screen.getByLabel('End call')).not.toBeVisible();
    await expect(bob.screen.getByLabel('Answer with audio')).not.toBeVisible();
    await expect(alice.screen.getByLabel('Audio call')).toBeVisible();
  }
  // The other way round: Bob calls, and Alice may still answer once she allows it.
  await openChat(bob, 'Alice');
  await bob.screen.keyboard.hide();
  await bob.screen.getByLabel('Audio call').tap();
  await expect(alice.screen.getByLabel('Answer with audio')).toBeVisible();
  allow(alice);
  await alice.screen.getByLabel('Answer with audio').tap();
  await talks(alice);
  await bob.screen.getByLabel('End call').tap();
  // The next test stops Bob's app, and then Alice would never hear that he hung up.
  await expect(alice.screen.getByLabel('End call')).not.toBeVisible({ timeout: 15_000 });
});

test('without notifications the app still works, and alerts come once they are allowed', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  takeAway(bob, 'POST_NOTIFICATIONS');
  // Android's question can take a while, and covers the app.
  for (let i = 0; i < 10 && !(await refuse(bob).isVisible()); i++) await wait(1);
  if (await refuse(bob).isVisible()) await refuse(bob).tap();
  await openTab(bob, 'Chats');
  await openChat(alice, 'Bob');
  await send(alice, `In the app ${tag}`);
  await openChat(bob, 'Alice');
  await expect(text(bob, `In the app ${tag}`)).toBeVisible();
  await openTab(bob, 'Chats');
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await send(alice, `No alert ${tag}`);
  await wait(10);
  expect(notifications(bob)).not.toContain('You may have new messages');
  allow(bob);
  adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  await wait(4);
  await openTab(bob, 'Chats');
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await wait(2);
  await send(alice, `With an alert ${tag}`);
  await expect.poll(() => notifications(bob), { timeout: 45_000 }).toMatch(/You may have new messages|Alice/);
  adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  // The tests after this one expect nothing unread.
  await openChat(bob, 'Alice');
  await openTab(bob, 'Chats');
});
