import { expect, test } from './support/phones';
import { adb, createAccount, field, fill, startOver, text } from './support/haydn';

// Both phones start empty. An invite that was taken back stops working, and the one before it still does. Written, not run yet.
test('an invite can be taken back, and the others stay', async ({ phones: { alice, bob } }) => {
  test.setTimeout(10 * 60_000);
  await startOver(alice, bob);
  await createAccount(alice, 'Alice');
  await createAccount(bob, 'Bob');
  const link = async () => {
    await text(alice, 'Copy link').tap();
    await text(alice, 'Join').first().tap();
    await alice.screen.getByLabel('Paste').tap();
    const found = (await text(alice, /^haydn:\/\//).first().getText()).trim();
    await fill(field(alice, 0), '');
    await alice.screen.keyboard.hide();
    await text(alice, 'Invite').first().tap();
    return found;
  };
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await expect(text(alice, 'Copy link')).toBeVisible({ timeout: 30_000 });
  const first = await link();
  await text(alice, 'New invite').tap();
  let second = first;
  await expect.poll(async () => (second = await link()), { timeout: 40_000 }).not.toBe(first);
  for (let i = 0; i < 3 && !(await text(alice, /^From /).isVisible()); i++) await alice.screen.swipe('up');
  await expect(text(alice, 'Open invites')).toBeVisible();
  await expect(text(alice, 'Take back')).toHaveCount(2);
  // The newest is the first one.
  await text(alice, 'Take back').first().tap();
  await expect(text(alice, 'Take back')).toHaveCount(1, { timeout: 30_000 });
  await expect(text(alice, 'Create one-time invite')).toBeVisible();
  await expect(text(alice, 'The one above')).toHaveCount(0);

  await bob.screen.getByLabel('New chat').tap();
  await text(bob, 'Join').first().tap();
  const ask = async (invite: string) => {
    await fill(field(bob, 0), invite);
    await bob.screen.keyboard.hide();
    await text(bob, /^Send (private )?request$/).tap();
  };
  await ask(second);
  await expect(text(bob, /invite.*(expired|used|not found)/i).first()).toBeVisible({ timeout: 30_000 });
  await expect(text(alice, /^Requests \(/)).toHaveCount(0);
  await ask(first);
  await expect(text(alice, 'Requests (1)')).toBeVisible({ timeout: 60_000 });
  // One that somebody answered is a request now.
  await expect(text(alice, 'Take back')).toHaveCount(0);
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
});
