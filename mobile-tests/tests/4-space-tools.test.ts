import { expect, test, type Phone } from './support/phones';
import { adb, fill, openActions, openChannel, openTab, send, text } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, which Alice owns and Bob has joined.
const tag = Date.now().toString(36).slice(-4);
const channel = `plans-${tag}`;

/** Opens a section of the Space info sheet, from a channel. */
async function openInfo(phone: Phone, section?: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').tap();
  if (section) await tap(phone, section);
}

/** Taps something in a sheet that may be below the visible part. */
async function tap(phone: Phone, label: string | RegExp, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  await found.scrollIntoViewIfNeeded();
  await found.tap();
}

/** A sheet can be scrolled past its own close button, so this uses Back. */
async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}

test.beforeAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
  }
});

test('Space messages can be reacted to, answered, edited, pinned and deleted', async ({ phones: { alice, bob } }) => {
  const first = `Draft ${tag}`;
  await send(bob, first);
  await expect(text(alice, first)).toBeVisible();

  await openActions(alice, first);
  await text(alice, '👍').tap();
  await expect(text(bob, /👍/)).toBeVisible();
  await openActions(alice, first);
  await alice.screen.getByLabel('Reply to message').tap();
  await send(alice, `Answer ${tag}`);
  await expect(text(bob, `Answer ${tag}`)).toBeVisible();

  // Only the author can edit, only a moderator can pin.
  await openActions(alice, first);
  await expect(alice.screen.getByLabel('Edit message')).not.toBeVisible();
  await alice.screen.getByLabel('Pin message').tap();
  await openActions(bob, first);
  await expect(bob.screen.getByLabel('Pin message')).not.toBeVisible();
  await bob.screen.getByLabel('Edit message').tap();
  await fill(bob.screen.getByRole('textfield').last(), `Final ${tag}`);
  await bob.screen.keyboard.hide();
  await text(bob, 'Save changes').tap();
  await expect(text(alice, `Final ${tag}`).first()).toBeVisible();
  await expect(text(alice, 'Not signed by the author')).not.toBeVisible();

  await bob.screen.getByLabel('Pinned messages').tap();
  await expect(text(bob, `Final ${tag}`).last()).toBeVisible();
  await closeSheet(bob);
  await openActions(alice, `Final ${tag}`);
  await alice.screen.getByLabel('Unpin message').tap();
  await openActions(alice, `Final ${tag}`);
  await alice.screen.getByLabel('Delete message').tap();
  await text(alice, 'Delete').last().tap();
  await expect(text(bob, `Final ${tag}`)).not.toBeVisible();
});

test('a channel can be created, slowed down, renamed and deleted', async ({ phones: { alice, bob } }) => {
  await alice.screen.getByLabel('Show channels or swipe right').tap();
  await alice.screen.getByLabel('Create channel').tap();
  await fill(alice.screen.getByRole('textfield').first(), channel);
  await alice.screen.keyboard.hide();
  await tap(alice, 'Create Channel', true);
  await openChannel(alice, channel);
  await openChannel(bob, channel);

  await openInfo(alice, 'Channel settings');
  await tap(alice, '60s');
  await tap(alice, 'Save channel');
  await expect(text(alice, 'Channel settings saved.')).toBeVisible();
  await closeSheet(alice);
  await send(bob, 'One');
  await expect(text(alice, 'One')).toBeVisible();
  // Refused, so it says why below the message.
  await send(bob, 'Two');
  await expect(text(bob, /^Slow mode is on/)).toBeVisible();
  await expect(text(alice, 'Two')).not.toBeVisible();

  await openInfo(alice, 'Channel settings');
  await fill(alice.screen.getByRole('textfield').first(), `new-${channel}`);
  await alice.screen.keyboard.hide();
  await tap(alice, 'Save channel');
  await expect(text(bob, `new-${channel}`).first()).toBeVisible();
  await tap(alice, 'Delete channel');
  await expect(text(alice, 'Cancel')).toBeVisible();
  await tap(alice, 'Delete channel', true);
  await expect(text(alice, 'Channel deleted.')).toBeVisible();
  await closeSheet(alice);
  await expect(text(bob, `new-${channel}`)).not.toBeVisible();
});

test('a role gives a member its permissions', async ({ phones: { alice, bob } }) => {
  await openChannel(alice, 'general');
  await openChannel(bob, 'general');

  await openInfo(alice, 'Roles');
  await fill(alice.screen.getByRole('textfield').first(), `Helper ${tag}`);
  await alice.screen.keyboard.hide();
  await tap(alice, 'Manage messages');
  await tap(alice, 'Create role');
  await expect(text(alice, 'Role created. Open Members to assign it.')).toBeVisible();
  await closeSheet(alice);
  await openInfo(alice, 'Members');
  await tap(alice, 'Bob');
  await tap(alice, `Helper ${tag}`, true);
  await tap(alice, 'Save roles');
  await expect(text(alice, 'Roles saved.')).toBeVisible();
  await closeSheet(alice);
  // The new role lets Bob pin Alice's message, which he could not do before.
  await send(alice, `From Alice ${tag}`);
  await expect(text(bob, `From Alice ${tag}`)).toBeVisible();
  await expect.poll(async () => {
    await openActions(bob, `From Alice ${tag}`);
    const allowed = await bob.screen.getByLabel('Pin message').isVisible();
    if (!allowed) await bob.screen.keyboard.hide();
    return allowed;
  }, { timeout: 30_000 }).toBe(true);
  await text(bob, '👍').tap();

});

test('a new invite code, removing, banning and leaving work', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  // The old code stops working, the new one lets Bob back in.
  const oldCode = await inviteCode(alice);
  await tap(alice, 'Rotate invite link');
  await expect(text(alice, 'Cancel')).toBeVisible();
  await tap(alice, 'Rotate invite link', true);
  await expect(text(alice, 'Invite link rotated.')).toBeVisible();
  await closeSheet(alice);
  const { id, code } = await inviteCode(alice);
  expect(code).not.toBe(oldCode.code);
  await closeSheet(alice);

  await removeBob(alice, 'Kick member', 'Member removed.');
  await expect(text(bob, 'Welcome everyone')).not.toBeVisible();
  await join(bob, id, oldCode.code);
  await expect(text(bob, 'Check the hub address and Space details.')).toBeVisible();
  await closeSheet(bob);
  await join(bob, id, code);
  await expect(text(bob, '2 members')).toBeVisible();

  await removeBob(alice, 'Ban member', 'Member banned.', false);
  await join(bob, id, code);
  await expect(text(bob, 'Check the hub address and Space details.')).toBeVisible();
  await alice.screen.getByLabel('Unban Bob').scrollIntoViewIfNeeded();
  await alice.screen.getByLabel('Unban Bob').tap();
  await expect(text(alice, 'Ban removed.')).toBeVisible();
  await closeSheet(alice);
  await text(bob, 'Join Space').last().tap();
  await expect(text(bob, '2 members')).toBeVisible();

  await openChannel(bob, 'general');
  await openInfo(bob, 'Leave Space');
  await expect(text(bob, 'Cancel')).toBeVisible();
  await tap(bob, 'Leave Space', true);
  await expect(text(bob, 'Welcome everyone')).not.toBeVisible();
  await join(bob, id, code);
  await expect(text(bob, '2 members')).toBeVisible();
});

const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';

/** Opens the invite sheet and reads what the QR code holds. */
async function inviteCode(phone: Phone) {
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await text(phone, 'Invite').first().tap();
  return { id: await text(phone, /^sp-[0-9a-f]{32}$/).getText(), code: await text(phone, /^[0-9a-f]{24}$/).getText() };
}

async function join(phone: Phone, id: string, code: string) {
  await phone.openUrl(`haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`);
  await text(phone, 'Join Space').last().tap();
}

async function removeBob(phone: Phone, action: string, done: string, close = true) {
  await openChannel(phone, 'general');
  await openInfo(phone, 'Members');
  await tap(phone, 'Bob');
  await tap(phone, action);
  await tap(phone, action, true);
  await expect(text(phone, done)).toBeVisible();
  if (close) await closeSheet(phone);
}
