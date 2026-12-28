import { APP, expect, test, type Phone } from './support/phones';
import { adb, arrivesBelow, openActions, openChat, pushFixture, send, tapNewestPhoto, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-4);
const shown = (phone: Phone) => phone.screen.getByLabel('Photo to view once');

test('a photo can be viewed once, and then it is gone on both phones', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  for (const phone of [alice, bob]) await phone.launchApp(APP);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await send(alice, `Once now ${tag}`);
  await expect(text(bob, `Once now ${tag}`)).toBeVisible();
  pushFixture(alice, 'photo.png', `/sdcard/Pictures/once-${tag}.png`);
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await tapNewestPhoto(alice);
  const add = text(alice, /^(Add|Done)( \(\d+\))?$/);
  await expect(text(alice, 'View once').or(add).first()).toBeVisible();
  if (await add.isVisible()) await add.tap();
  await text(alice, 'View once').tap();
  await alice.screen.getByLabel('Send message').tap();
  await arrivesBelow(bob, text(bob, 'View-once photo'), `Once now ${tag}`);
  // The sender can't open it again, and nobody can pass it on.
  await expect(text(alice, 'View-once photo').last()).toBeVisible();
  await expect(text(alice, 'Tap to open')).not.toBeVisible();
  await openActions(bob, 'View-once photo');
  for (const no of ['Forward', 'Save photo', 'Copy text']) await expect(bob.screen.getByLabel(no)).not.toBeVisible();
  adb(bob, 'shell', 'input keyevent KEYCODE_BACK');
  await text(bob, 'Tap to open').last().tap();
  await expect(shown(bob)).toBeVisible();
  await bob.screen.getByLabel('Close photo').tap();
  await expect(shown(bob)).not.toBeVisible();
  for (const phone of [alice, bob]) await expect(text(phone, 'Photo opened').last()).toBeVisible({ timeout: 30_000 });
  await expect(text(bob, 'Tap to open')).not.toBeVisible();
  // Not after a restart either.
  await bob.terminateApp(APP);
  await bob.launchApp(APP);
  await openChat(bob, 'Alice');
  await expect(text(bob, 'Photo opened').last()).toBeVisible();
  await expect(text(bob, 'Tap to open')).not.toBeVisible();
});
