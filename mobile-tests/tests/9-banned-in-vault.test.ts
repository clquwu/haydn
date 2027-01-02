import { expect, test, type Phone } from './support/phones';
import { adb, fill, openChannel, openClub, openTab, tapInSheet, text } from './support/haydn';

// Needs Alice and Bob from 1-chat.test.ts and the Club Space from 4-groups-spaces.test.ts.
const tag = Date.now().toString(36).slice(-4);
const vault = `ban-vault-${tag}`;
const BANNED_NOTICE = 'Bob was banned from this Space. If they are in this vault, remove them here.';
const VAULT_BAN_HINT = /Private vaults are separate\. If they are in one/;

test.describe.configure({ mode: 'serial' });

async function tap(phone: Phone, label: string | RegExp, last = false) {
  await tapInSheet(phone, last ? text(phone, label).last() : text(phone, label).first());
}

async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}

test('banning a vault member from the Space shows the banned-person notice in the vault', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await openClub(alice);
  const channels = alice.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await alice.screen.getByLabel('Create channel').tap();
  await fill(alice.screen.getByRole('textfield').first(), vault);
  await alice.screen.keyboard.hide();
  await tap(alice, 'Private vault', true);
  await tap(alice, 'Create Channel', true);
  await openChannel(alice, vault);
  await text(alice, 'Activate encrypted vault').first().tap();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Activate encrypted vault').last().tap();
  await expect(text(alice, 'Private vault · Encrypted')).toBeVisible({ timeout: 60_000 });

  await openClub(bob);
  await openChannel(bob, vault);
  await text(bob, 'Use this group').first().tap({ timeout: 90_000 });
  await expect(text(bob, 'Private vault · Encrypted')).toBeVisible({ timeout: 60_000 });

  // Ban Bob from the Space.
  await openChannel(alice, 'general');
  await alice.screen.getByLabel('Space info and members').first().tap();
  await tap(alice, 'Members');
  await tap(alice, 'Bob');
  await tap(alice, 'Ban member');
  await expect(text(alice, VAULT_BAN_HINT)).toBeVisible();
  await tap(alice, 'Ban member', true);
  await expect(text(alice, 'Member banned.')).toBeVisible({ timeout: 45_000 });
  await closeSheet(alice);

  // Verify Alice's vault shows the exact VaultLeavers notice string.
  await openTab(alice, 'Spaces');
  await openChannel(alice, vault);
  await expect(text(alice, BANNED_NOTICE)).toBeVisible({ timeout: 60_000 });
});

test('the vault maker can remove the banned member from the notice', async ({ phones: { alice } }) => {
  test.setTimeout(180_000);
  await openTab(alice, 'Spaces');
  await openChannel(alice, vault);
  await expect(text(alice, BANNED_NOTICE)).toBeVisible();

  // VaultLeavers sets opensMembers = true, so tapping the button below the notice opens the vault members/chat info sheet.
  await text(alice, 'Show members').last().tap();
  const removeBob = alice.screen.getByLabel('Remove Bob');
  await expect(removeBob).toBeVisible({ timeout: 30_000 });
  await removeBob.tap();
  await text(alice, /^Remove$/).last().tap();
  await expect(removeBob).not.toBeVisible({ timeout: 30_000 });
  await alice.screen.getByLabel('Close chat info').tap();

  await expect(text(alice, 'You removed Bob.')).toBeVisible({ timeout: 30_000 });
  // Stays: Haydn can't tell which vault member the banned Space account was.
  await expect(text(alice, BANNED_NOTICE)).toBeVisible();
});
