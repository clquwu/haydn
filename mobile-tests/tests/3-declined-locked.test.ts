import { APP, expect, test } from './support/phones';
import { adb, lock, notifications, openChat, openTab, send, text, unlock } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.

// The caller hears of it when the phone is unlocked within a minute. Later there is nobody left to tell.
for (const [when, seconds] of [['right after', 8], ['a minute after', 70]] as const) test(`a call declined on the lock screen is not listed as missed when unlocking ${when} the caller gave up`, async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  const tag = Date.now().toString(36).slice(-4);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await send(alice, `Before the declined call ${tag}`);
  await expect(text(bob, `Before the declined call ${tag}`)).toBeVisible();
  await alice.screen.keyboard.hide();
  await openTab(bob, 'Chats');
  lock(bob);
  try {
    await alice.screen.getByLabel('Audio call').tap();
    await expect.poll(() => notifications(bob), { timeout: 20_000 }).toContain('Incoming call');
    if (!(await text(bob, /Decline/).first().isVisible())) await bob.screen.getByLabel('Expand').first().tap();
    await text(bob, /Decline/).first().tap();
    await expect.poll(() => notifications(bob), { timeout: 20_000 }).not.toContain('Incoming call');
    // A locked phone can't sign anything, so Alice only hears of it once it is unlocked. She gives up before that.
    await alice.screen.getByLabel('End call').tap();
    await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
    await new Promise((done) => setTimeout(done, seconds * 1_000));
  } finally {
    await unlock(bob);
  }
  adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  await openChat(bob, 'Alice');
  await send(alice, `After the declined call ${tag}`);
  await expect(text(bob, `After the declined call ${tag}`)).toBeVisible();
  const from = (await text(bob, `Before the declined call ${tag}`).boundingBox())!.y;
  const missed = text(bob, /Missed audio call/);
  for (let i = 0; i < await missed.count(); i++) expect((await missed.nth(i).boundingBox())!.y).toBeLessThan(from);
});
