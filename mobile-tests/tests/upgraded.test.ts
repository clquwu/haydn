import { APP, expect, test } from './support/phones';
import { adb, arrivesBelow, openActions, openChannel, openChat, openTab, pushFixture, send, text } from './support/haydn';

// Run by hand: 1-chat and 4-groups-spaces with an older version, then install this one over it without clearing anything, then this.
const tag = Date.now().toString(36).slice(-4);

test('chats, groups and Spaces of an older version go on', async ({ phones: { alice, bob } }) => {
  test.setTimeout(400_000);
  for (const phone of [alice, bob]) { adb(phone, 'shell', 'am', 'force-stop', APP); await phone.launchApp(APP); }
  for (const [phone, other] of [[alice, 'Bob'], [bob, 'Alice']] as const) {
    await openTab(phone, 'Chats');
    await openChat(phone, other);
    await expect(text(phone, 'Back again')).toBeVisible();
  }
  await send(alice, `New version ${tag}`);
  await expect(text(bob, `New version ${tag}`)).toBeVisible();
  await openActions(bob, `New version ${tag}`);
  await text(bob, '👍').tap();
  await expect(text(alice, /^👍/).first()).toBeVisible();
  pushFixture(bob, 'photo.png', `/sdcard/Pictures/upgraded-${tag}.png`);
  await bob.screen.keyboard.hide();
  await bob.screen.getByLabel('Attach photo or file').tap();
  await text(bob, 'Photo').tap();
  await text(bob, /^(Photo|GIF|Animated).* taken on/i).first().tap();
  await text(bob, 'Send').last().tap();
  await arrivesBelow(alice, alice.screen.getByLabel('Photo', { exact: true }), `New version ${tag}`, 60_000);

  await alice.screen.keyboard.hide();
  await bob.screen.keyboard.hide();
  await alice.screen.getByLabel('Audio call').tap();
  await bob.screen.getByLabel('Answer with audio').tap();
  for (const phone of [alice, bob]) await expect(text(phone, /^\d\d:\d\d$/)).toBeVisible();
  await alice.screen.getByLabel('End call').tap();

  for (const phone of [alice, bob]) { await openTab(phone, 'Chats'); await text(phone, /^Trip /).first().tap(); }
  await send(bob, `Group goes on ${tag}`);
  await expect(text(alice, `Group goes on ${tag}`)).toBeVisible({ timeout: 45_000 });
  for (const phone of [alice, bob]) { await openTab(phone, 'Spaces'); await openChannel(phone, 'general'); await expect(text(phone, 'Welcome everyone')).toBeVisible(); }
  await send(alice, `Space goes on ${tag}`);
  await expect(text(bob, `Space goes on ${tag}`)).toBeVisible({ timeout: 45_000 });
  for (const phone of [alice, bob]) await openChannel(phone, 'core-vault');
  await send(bob, `Vault goes on ${tag}`);
  await expect(text(alice, `Vault goes on ${tag}`)).toBeVisible({ timeout: 45_000 });
});
