import { APP, expect } from './support/phones';
import { adb, createAccount, lock, notifications, openChat, openTab, text, unlock } from './support/haydn';
import { befriend, startOver, test } from './support/three';

startOver();

const timer = /^\d\d:\d\d$/;

test('declining on the lock screen does not decline who calls right after', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(400_000);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  await befriend(alice, carol, 'Carol');
  for (const phone of [bob, carol]) { await openChat(phone, 'Alice'); await phone.screen.keyboard.hide(); }
  await openTab(alice, 'Chats');
  lock(alice);
  try {
    await bob.screen.getByLabel('Audio call').tap();
    await expect.poll(() => notifications(alice), { timeout: 30_000 }).toContain('Incoming call');
    if (!(await text(alice, /Decline/).first().isVisible())) await alice.screen.getByLabel('Expand').first().tap();
    await text(alice, /Decline/).first().tap();
    await expect.poll(() => notifications(alice), { timeout: 20_000 }).not.toContain('Incoming call');
    await carol.screen.getByLabel('Audio call').tap();
    // The locked phone doesn't know who it is, only that it is another call.
    await expect.poll(() => notifications(alice), { timeout: 30_000 }).toContain('Incoming call');
  } finally {
    await unlock(alice);
  }
  adb(alice, 'shell', `am start -n ${APP}/.MainActivity`);
  await alice.screen.getByLabel('Answer with audio').tap({ timeout: 30_000 });
  for (const phone of [alice, carol]) await expect(text(phone, timer)).toBeVisible({ timeout: 30_000 });
  // Bob hears that he was turned away, and nobody connects him.
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 60_000 });
  await carol.screen.getByLabel('End call').tap();
  await expect(alice.screen.getByLabel('End call')).not.toBeVisible({ timeout: 30_000 });
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await expect(text(alice, /Missed audio call/)).not.toBeVisible();
});
