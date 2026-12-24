import { expect, test, type Phone } from './support/phones';
import { adb, fill, joinSpace, openChannel, openTab, send, text, tapAdd } from './support/haydn';

// Needs Alice and Bob from 1-chat.test.ts. Bob starts to delete his account and then keeps it.
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const tag = Date.now().toString(36).slice(-4);
const space = `Handed ${tag}`;

async function tap(phone: Phone, label: string | RegExp, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  for (let i = 0; i < 12 && !(await found.isVisible()); i++) await phone.screen.swipe('up');
  await found.tap();
}

test('a Space handed over while an account is being deleted is not deleted without asking', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), space);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  const [id, code] = [await text(alice, /^sp-[0-9a-f]{32}$/).getText(), await text(alice, /^[0-9a-f]{24}$/).getText()];
  await alice.screen.getByLabel('Close sheet').first().tap();
  await joinSpace(bob, space, `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`);
  await openChannel(alice, 'general');
  await send(alice, `Keep this ${tag}`);

  await openTab(bob, 'You');
  await tap(bob, 'Delete account');
  await expect(text(bob, 'What stays')).toBeVisible();
  const more = text(bob, /^Delete (this Space|these \d+ Spaces) too$/);
  if (await more.count()) await tap(bob, /^Delete (this Space|these \d+ Spaces) too$/);
  await tap(bob, 'Delete my account');
  await expect(text(bob, 'Delete for good')).toBeVisible();
  // Bob is one tap away from the end when the Space becomes his.
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Space info and members').tap();
  await tap(alice, 'Members');
  await tap(alice, 'Bob');
  await tap(alice, 'Transfer ownership');
  await tap(alice, 'Transfer ownership', true);
  await expect(text(alice, 'Ownership transferred.')).toBeVisible();

  // Bob's phone hears of it by itself, takes back what he agreed to, and asks about the new Space.
  await expect(text(bob, 'Spaces you own')).toBeVisible({ timeout: 60_000 });
  await expect(text(bob, new RegExp(space)).first()).toBeVisible({ timeout: 60_000 });
  await expect(text(bob, 'Delete for good')).not.toBeVisible();
  await tap(bob, 'Delete my account');
  await new Promise((done) => setTimeout(done, 1_500));
  await expect(text(bob, 'Delete for good')).not.toBeVisible();
  adb(bob, 'shell', 'input keyevent KEYCODE_BACK');
  await alice.screen.keyboard.hide();
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
  await openTab(bob, 'Spaces');
  await text(bob, space).first().tap();
  await openChannel(bob, 'general');
  await expect(text(bob, `Keep this ${tag}`)).toBeVisible({ timeout: 60_000 });
  await send(bob, `Still mine ${tag}`);
  await openTab(alice, 'Spaces');
  await openChannel(alice, 'general');
  await expect(text(alice, `Still mine ${tag}`)).toBeVisible({ timeout: 60_000 });
});
