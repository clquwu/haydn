import { APP, expect, test } from './support/phones';
import { arrivesBelow, fill, openActions, openChat, pushFixture, send, sendNewestPhoto, tapAction, tapNewestPhoto, text } from './support/haydn';

// Run by hand: install an older version on Bob's phone only, clear both, then 1-chat, then this.
const tag = Date.now().toString(36).slice(-4);
const notice = /this version can’t show/;

test('a chat with an older version goes on, and it says what it can’t show', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  for (const phone of [alice, bob]) await phone.launchApp(APP);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await send(alice, `From new ${tag}`);
  await expect(text(bob, `From new ${tag}`)).toBeVisible();
  await send(bob, `From old ${tag}`);
  await expect(text(alice, `From old ${tag}`)).toBeVisible();
  await openActions(bob, `From new ${tag}`);
  await text(bob, '👍').tap();
  await expect(text(alice, /^👍/).first()).toBeVisible();

  const photo = (name: string) => pushFixture(alice, 'photo.png', `/sdcard/Pictures/${name}-${tag}.png`);
  photo('old');
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await sendNewestPhoto(alice);
  await arrivesBelow(bob, bob.screen.getByLabel('Photo', { exact: true }), `From old ${tag}`, 60_000);

  // What the older one doesn't know, it says, and it doesn't stop there.
  photo('once');
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await tapNewestPhoto(alice);
  const add = text(alice, /^(Add|Done)( \(\d+\))?$/);
  await expect(text(alice, 'View once').or(add).first()).toBeVisible();
  if (await add.isVisible()) await add.tap();
  await text(alice, 'View once').tap();
  await alice.screen.getByLabel('Send message').tap();
  await expect(text(bob, notice).last()).toBeVisible({ timeout: 60_000 });
  await send(alice, `Still here ${tag}`);
  await expect(text(bob, `Still here ${tag}`)).toBeVisible();

  await openActions(alice, `Still here ${tag}`);
  await tapAction(alice, 'Edit message');
  await fill(alice.screen.getByRole('textfield').last(), `Changed ${tag}`);
  await alice.screen.keyboard.hide();
  await text(alice, 'Save changes').tap();
  await send(bob, `Old goes on ${tag}`);
  await expect(text(alice, `Old goes on ${tag}`)).toBeVisible();

  await alice.screen.keyboard.hide();
  await bob.screen.keyboard.hide();
  await alice.screen.getByLabel('Audio call').tap();
  await bob.screen.getByLabel('Answer with audio').tap();
  for (const phone of [alice, bob]) await expect(text(phone, /^\d\d:\d\d$/)).toBeVisible();
  await alice.screen.getByLabel('End call').tap();
});
