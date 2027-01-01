import { APP, expect, type Phone } from './support/phones';
import { adb, allow, createAccount, fill, joinSpace, openChannel, openTab, tapInSheet, text } from './support/haydn';
import { befriend, startOver, test } from './support/three';

startOver();

// Bans have to stay when the person who made them isn't a moderator any more.
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const tag = Date.now().toString(36).slice(-4);
const club = `Strict ${tag}`;
let link = '';

async function tap(phone: Phone, label: string | RegExp, last = false) {
  await tapInSheet(phone, last ? text(phone, label).last() : text(phone, label).first());
}
async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}
async function openMembers(phone: Phone) {
  await openChannel(phone, 'general');
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').first().tap();
  await tap(phone, 'Members');
}
async function moderator(alice: Phone, name: string) {
  await openMembers(alice);
  await tap(alice, name);
  await tap(alice, 'Moderator', true);
  await tap(alice, 'Save roles');
  await expect(text(alice, 'Roles saved.')).toBeVisible();
  await closeSheet(alice);
}
/** Bob does it, who is a moderator. */
async function ban(bob: Phone, name: string) {
  await openMembers(bob);
  await tap(bob, name);
  await tap(bob, 'Ban member');
  await expect(text(bob, 'Cancel')).toBeVisible();
  await tap(bob, 'Ban member', true);
  await expect(text(bob, 'Member banned.')).toBeVisible({ timeout: 45_000 });
  await closeSheet(bob);
}
async function seesBans(phone: Phone, ...names: string[]) {
  await openMembers(phone);
  for (const name of names) {
    const button = phone.screen.getByLabel(`Unban ${name}`);
    await expect.poll(async () => {
      if (await button.isVisible()) return true;
      await button.scrollIntoViewIfNeeded().catch(() => {});
      return button.isVisible();
    }, { timeout: 60_000 }).toBe(true);
  }
}

test('a moderator bans two people', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(600_000);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
  await openTab(alice, 'Spaces');
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), club);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  const [id, code] = [await text(alice, /^sp-[0-9a-f]{32}$/).getText(), await text(alice, /^[0-9a-f]{24}$/).getText()];
  await alice.screen.getByLabel('Close Invite people').tap();
  link = `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`;
  await joinSpace(bob, club, link);
  await moderator(alice, 'Bob');

  // The same phone twice, with a new account.
  for (const name of ['Carol', 'Carla']) {
    if (name === 'Carla') {
      adb(carol, 'shell', 'pm', 'clear', APP);
      await carol.launchApp(APP);
      allow(carol);
    }
    await createAccount(carol, name);
    await carol.openUrl(link);
    await text(carol, 'Join Space').last().tap();
    await expect(text(carol, '3 members')).toBeVisible({ timeout: 45_000 });
    await ban(bob, name);
    await expect(text(carol, club)).not.toBeVisible({ timeout: 90_000 });
  }
  await seesBans(alice, 'Carol', 'Carla');
  await closeSheet(alice);
});

test('both bans stay when the moderator is removed', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(400_000);
  await openMembers(alice);
  await tap(alice, 'Bob');
  await tap(alice, 'Kick member');
  await expect(text(alice, 'Cancel')).toBeVisible();
  await tap(alice, 'Kick member', true);
  await expect(text(alice, 'Member removed.')).toBeVisible({ timeout: 45_000 });
  await closeSheet(alice);
  await expect(text(bob, club)).not.toBeVisible({ timeout: 90_000 });
  // Read again from the server, not only from what the phone had.
  adb(alice, 'shell', 'am', 'force-stop', APP);
  await alice.launchApp(APP);
  await openTab(alice, 'Spaces');
  await seesBans(alice, 'Carol', 'Carla');
  await closeSheet(alice);
  await carol.openUrl(link);
  await text(carol, 'Join Space').last().tap();
  await expect(text(carol, 'Check the hub address and Space details.')).toBeVisible({ timeout: 45_000 });
});

test('a new moderator sees the older bans and can lift one', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(400_000);
  // Without anything from before, so all of it comes from the server.
  await joinSpace(bob, club, link);
  await moderator(alice, 'Bob');
  await seesBans(bob, 'Carol', 'Carla');
  const lift = bob.screen.getByLabel('Unban Carla');
  await lift.scrollIntoViewIfNeeded();
  await lift.tap();
  await expect(text(bob, 'Ban removed.')).toBeVisible({ timeout: 45_000 });
  await closeSheet(bob);
  await text(carol, 'Join Space').last().tap();
  await expect(text(carol, '3 members')).toBeVisible({ timeout: 45_000 });
  await seesBans(alice, 'Carol');
  await expect(alice.screen.getByLabel('Unban Carla')).not.toBeVisible();
  await closeSheet(alice);
});
