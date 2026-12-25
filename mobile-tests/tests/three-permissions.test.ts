import { expect, type Phone } from './support/phones';
import { adb, createAccount, fill, joinSpace, openActions, openChannel, openTab, send, text } from './support/haydn';
import { befriend, startOver, test } from './support/three';

startOver();

const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const tag = Date.now().toString(36).slice(-4);
let link = '';

async function tap(phone: Phone, label: string | RegExp, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  await found.scrollIntoViewIfNeeded();
  await found.tap();
}

async function openInfo(phone: Phone, section: string) {
  await openChannel(phone, 'general');
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').tap();
  await tap(phone, section);
}

async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}

test('a moderator manages members, but not the owner and not the roles', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(500_000);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
  await befriend(alice, carol, 'Carol');
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
  await openTab(alice, 'Spaces');
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), `Rules ${tag}`);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  const [id, code] = [await text(alice, /^sp-[0-9a-f]{32}$/).getText(), await text(alice, /^[0-9a-f]{24}$/).getText()];
  await alice.screen.getByLabel('Close sheet').first().tap();
  link = `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`;
  await joinSpace(bob, `Rules ${tag}`, link);
  await carol.openUrl(link);
  await text(carol, 'Join Space').last().tap();
  await expect(text(carol, '3 members')).toBeVisible();

  await openInfo(alice, 'Members');
  await tap(alice, 'Bob');
  await tap(alice, 'Moderator', true);
  await tap(alice, 'Save roles');
  await expect(text(alice, 'Roles saved.')).toBeVisible();
  await closeSheet(alice);

  await openChannel(carol, 'general');
  await send(carol, `Rude ${tag}`);
  await openChannel(bob, 'general');
  await expect(text(bob, `Rude ${tag}`)).toBeVisible();
  await openActions(bob, `Rude ${tag}`);
  await bob.screen.getByLabel('Delete message').tap();
  await text(bob, 'Delete').last().tap();
  await expect(text(carol, `Rude ${tag}`)).not.toBeVisible();

  await openInfo(bob, 'Members');
  await tap(bob, 'Carol');
  // Only the owner gives roles or the Space away.
  await expect(text(bob, 'Kick member')).toBeVisible();
  await expect(text(bob, 'Save roles')).not.toBeVisible();
  await expect(text(bob, 'Transfer ownership')).not.toBeVisible();
  await tap(bob, 'Kick member');
  await tap(bob, 'Kick member', true);
  await expect(text(bob, 'Member removed.')).toBeVisible();
  await closeSheet(bob);
  await expect(text(carol, `Rules ${tag}`)).not.toBeVisible({ timeout: 60_000 });
  await carol.openUrl(link);
  await text(carol, 'Join Space').last().tap();
  await expect(text(carol, '3 members')).toBeVisible();
});

test('a moderator moves a member off the stage, and not the owner', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(300_000);
  for (const phone of [alice, bob, carol]) {
    const channels = phone.screen.getByLabel('Show channels or swipe right');
    if (await channels.isVisible()) await channels.tap();
    await text(phone, 'town-hall').first().tap();
    await expect(phone.screen.getByLabel('Leave voice channel')).toBeVisible({ timeout: 60_000 });
  }
  await openInfo(bob, 'Audio stage');
  const move = bob.screen.getByLabel('Move to audience, Carol');
  await move.scrollIntoViewIfNeeded();
  await expect(bob.screen.getByLabel('Move to audience, Alice')).not.toBeVisible();
  await move.tap();
  await openInfo(carol, 'Audio stage');
  await expect(text(carol, 'Raise hand')).toBeVisible({ timeout: 30_000 });
  await expect(carol.screen.getByLabel(/^(Move to audience|Mute) /)).not.toBeVisible();
  await closeSheet(carol);
  await closeSheet(bob);
});

test('somebody banned by a moderator can’t come back until the ban is removed', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(300_000);
  await openInfo(bob, 'Members');
  await tap(bob, 'Carol');
  await tap(bob, 'Ban member');
  await tap(bob, 'Ban member', true);
  await expect(text(bob, 'Member banned.')).toBeVisible();
  await expect(carol.screen.getByLabel('Leave voice channel')).not.toBeVisible({ timeout: 60_000 });
  await carol.openUrl(link);
  await text(carol, 'Join Space').last().tap();
  await expect(text(carol, 'Check the hub address and Space details.')).toBeVisible();
  // The owner can lift what a moderator did, and the moderator too.
  // Also later, not only right after the ban.
  await closeSheet(bob);
  await openInfo(bob, 'Members');
  await bob.screen.getByLabel('Unban Carol').scrollIntoViewIfNeeded();
  await bob.screen.getByLabel('Unban Carol').tap();
  await expect(text(bob, 'Ban removed.')).toBeVisible();
  await closeSheet(bob);
  await text(carol, 'Join Space').last().tap();
  await expect(text(carol, '3 members')).toBeVisible();
  await expect(text(alice, `Rules ${tag}`).first()).toBeVisible();
});
