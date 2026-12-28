import { expect, test, type Phone } from './support/phones';
import { adb, lock, lockedCallButton, notifications, openChat, openTab, send, text, unlock } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts, and `turnserver` (brew install coturn).
// Bob's app is closed or his phone locked, and Alice writes and calls.
const timer = /^\d\d:\d\d$/;
// With a lock that only wants a swipe (HAYDN_NO_PIN), Haydn can tell what kind of call it is.
const ringing = /Incoming (audio )?call/;
const open = (phone: Phone) => adb(phone, 'shell', 'am start -n chat.haydn.app/.MainActivity');

/** Swipes the app away from the recent apps list. */
function swipeAway(phone: Phone) {
  adb(phone, 'shell', 'input keyevent KEYCODE_HOME');
  const task = adb(phone, 'shell', 'am stack list').match(/taskId=(\d+): chat\.haydn\.app/)?.[1];
  adb(phone, 'shell', `am stack remove ${task}`);
}

test.beforeEach(async ({ phones: { alice, bob } }) => {
  open(bob);
  await openChat(alice, 'Bob');
  await alice.screen.keyboard.hide();
});

test('a message arrives after the app is swiped away, and its notification opens Haydn', async ({ phones: { alice, bob } }) => {
  await openTab(bob, 'Chats');
  swipeAway(bob);
  await send(alice, 'Are you there?');
  await alice.screen.keyboard.hide();
  await expect.poll(() => notifications(bob), { timeout: 20_000 }).toContain('Are you there?');
  adb(bob, 'shell', 'cmd statusbar expand-notifications');
  await text(bob, 'Are you there?').first().tap();
  // It opens the chat itself.
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 20_000 });
  await expect(text(bob, 'Are you there?').last()).toBeVisible();
  expect(notifications(bob)).not.toContain('You may have new messages');
});

test('a call rings while the app is closed and can be answered from the notification', async ({ phones: { alice, bob } }) => {
  await openTab(bob, 'Chats');
  swipeAway(bob);
  await alice.screen.getByLabel('Audio call').tap();
  await expect.poll(() => notifications(bob), { timeout: 20_000 }).toContain('Incoming audio call');
  adb(bob, 'shell', 'cmd statusbar expand-notifications');
  await text(bob, /answer/i).first().tap();
  await expect(text(alice, timer)).toBeVisible();
  await expect(text(bob, timer)).toBeVisible();

  // The call goes on while Bob uses another app.
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await expect.poll(() => notifications(bob)).toContain('Call in progress');
  await alice.screen.getByLabel('End call').tap();
  await expect.poll(() => notifications(bob)).not.toContain('Call in progress');
});

test('a locked phone rings without showing who calls, and answers once unlocked', async ({ phones: { alice, bob } }) => {
  test.setTimeout(90_000);
  await openTab(bob, 'Chats');
  lock(bob);
  try {
    await alice.screen.getByLabel('Audio call').tap();
    await expect.poll(() => notifications(bob), { timeout: 20_000 }).toMatch(ringing);
    expect(notifications(bob)).not.toContain('Alice');
    // The screen comes on a moment after the ringing starts.
    await expect.poll(() => adb(bob, 'shell', 'dumpsys power | grep mWakefulness='), { timeout: 5_000 }).toContain('Awake');
    await lockedCallButton(bob, /answer/i);
    if (!process.env.HAYDN_NO_PIN) adb(bob, 'shell', 'sleep 2; input text 1234; sleep 1; input keyevent KEYCODE_ENTER');
    await expect(text(alice, timer)).toBeVisible();
    await expect(text(bob, timer)).toBeVisible();
    await alice.screen.getByLabel('End call').tap();
    await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
  } finally {
    await unlock(bob);
  }
});

test('a locked phone alerts for a message, and lists a call nobody answered as missed', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  await openTab(bob, 'Chats');
  lock(bob);
  try {
    await send(alice, 'Sent to a locked phone');
    await alice.screen.keyboard.hide();
    await expect.poll(() => notifications(bob), { timeout: 20_000 }).toContain('You may have new messages');
    await alice.screen.getByLabel('Audio call').tap();
    await expect.poll(() => notifications(bob), { timeout: 20_000 }).toMatch(ringing);
    await alice.screen.getByLabel('End call').tap();
    await expect.poll(() => notifications(bob), { timeout: 20_000 }).not.toMatch(ringing);
  } finally {
    await unlock(bob);
  }
  open(bob);
  await openChat(bob, 'Alice');
  await expect(text(bob, 'Sent to a locked phone').last()).toBeVisible();
  await expect(text(bob, 'Missed audio call').last()).toBeVisible();
});
