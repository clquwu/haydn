import { expect, test, type Phone } from './support/phones';
import { adb, fill, openActions, openChannel, openTab, send, text } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, which Alice owns and Bob has joined, without a role.
const tag = Date.now().toString(36).slice(-4);
test.describe.configure({ mode: 'serial' });

async function openInfo(phone: Phone, section?: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').tap();
  await expect(text(phone, 'Roles').first()).toBeVisible();
  if (section) await tap(phone, section);
}

async function tap(phone: Phone, label: string | RegExp, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  await found.scrollIntoViewIfNeeded();
  await found.tap();
}

async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}

async function showChannels(phone: Phone) {
  await phone.screen.keyboard.hide();
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await expect(text(phone, 'announcements').first()).toBeVisible();
}

/** Alice turns these roles of Bob on or off. */
async function changeRoles(alice: Phone, ...roles: string[]) {
  await openInfo(alice, 'Members');
  await tap(alice, 'Bob');
  for (const role of roles) await tap(alice, role, true);
  await tap(alice, 'Save roles');
  await expect(text(alice, 'Roles saved.')).toBeVisible();
  await closeSheet(alice);
}

const canCreate = (phone: Phone) => phone.screen.getByLabel('Create channel');

test.beforeAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
  }
});

test('a member without a role can read and post, and nothing else', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await showChannels(bob);
  await expect(canCreate(bob)).not.toBeVisible();
  await expect(text(bob, 'Invite')).not.toBeVisible();
  // Alice may post in the announcements, Bob only reads and reacts.
  await openChannel(alice, 'announcements');
  await openChannel(bob, 'announcements');
  await send(alice, `News ${tag}`);
  await expect(text(bob, `News ${tag}`)).toBeVisible();
  await expect(bob.screen.getByRole('textfield')).not.toBeVisible();
  await expect(text(bob, 'You can’t post in this channel')).toBeVisible();
  await openActions(bob, `News ${tag}`);
  await expect(bob.screen.getByLabel('Pin message')).not.toBeVisible();
  await expect(bob.screen.getByLabel('Delete message')).not.toBeVisible();
  await expect(bob.screen.getByLabel('Reply to message')).not.toBeVisible();
  await text(bob, '👍').tap();
  await expect(text(alice, /👍/).first()).toBeVisible();
  // He sees who is there, but has no buttons for them.
  await openInfo(bob, 'Members');
  await expect(text(bob, 'Channel settings')).not.toBeVisible();
  await expect(text(bob, 'Sync backup hubs')).not.toBeVisible();
  await tap(bob, 'Alice');
  for (const label of ['Kick member', 'Ban member', 'Save roles', 'Transfer ownership']) await expect(text(bob, label)).not.toBeVisible();
  await closeSheet(bob);
});

test('a moderator can do their work, but nothing to the owner', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openChannel(alice, 'general');
  await changeRoles(alice, 'Moderator');
  await openChannel(alice, 'announcements');
  // Nothing has to be opened again on Bob's phone.
  await expect(bob.screen.getByRole('textfield').last()).toBeVisible({ timeout: 45_000 });
  await send(bob, `Bob announces ${tag}`);
  await expect(text(alice, `Bob announces ${tag}`)).toBeVisible();
  await openActions(bob, `News ${tag}`);
  await bob.screen.getByLabel('Delete message').tap();
  await text(bob, 'Delete').last().tap();
  await expect(text(alice, `News ${tag}`)).not.toBeVisible();
  await showChannels(bob);
  await canCreate(bob).tap();
  await fill(bob.screen.getByRole('textfield').first(), `mod-${tag}`);
  await bob.screen.keyboard.hide();
  await tap(bob, 'Create Channel', true);
  await showChannels(alice);
  await expect(text(alice, `mod-${tag}`).first()).toBeVisible({ timeout: 45_000 });
  await openChannel(bob, 'general');
  await openInfo(bob, 'Members');
  await tap(bob, 'Alice');
  for (const label of ['Kick member', 'Ban member', 'Save roles', 'Transfer ownership']) await expect(text(bob, label)).not.toBeVisible();
  await closeSheet(bob);
});

test('permissions that are taken away are gone at once, also in an open sheet', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await showChannels(bob);
  await canCreate(bob).tap();
  await fill(bob.screen.getByRole('textfield').first(), `late-${tag}`);
  await openChannel(alice, 'general');
  await changeRoles(alice, 'Moderator');
  await expect(text(bob, 'Create Channel')).not.toBeVisible({ timeout: 45_000 });
  await expect(canCreate(bob)).not.toBeVisible();
  await openChannel(bob, 'announcements');
  await expect(bob.screen.getByRole('textfield')).not.toBeVisible();
});

test('a role for channels only gives nothing else', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openChannel(alice, 'general');
  await openInfo(alice, 'Roles');
  await fill(alice.screen.getByRole('textfield').first(), `Builder ${tag}`);
  await alice.screen.keyboard.hide();
  await tap(alice, 'Manage channels');
  await tap(alice, 'Create role');
  await expect(text(alice, 'Role created. Open Members to assign it.')).toBeVisible();
  await closeSheet(alice);
  await changeRoles(alice, `Builder ${tag}`);
  await send(alice, `Still here ${tag}`);
  await openChannel(bob, 'general');
  await expect(text(bob, `Still here ${tag}`)).toBeVisible();
  await openActions(bob, `Still here ${tag}`);
  await expect(bob.screen.getByLabel('Delete message')).not.toBeVisible();
  await bob.screen.keyboard.hide();
  await text(bob, '👍').tap();
  await openInfo(bob, 'Members');
  await closeSheet(bob);
  await openInfo(bob, 'Channel settings');
  await tap(bob, `#mod-${tag}`);
  await tap(bob, 'Delete channel');
  await tap(bob, 'Delete channel', true);
  await expect(text(bob, 'Channel deleted.')).toBeVisible();
  await closeSheet(bob);
  await showChannels(alice);
  await expect(text(alice, `mod-${tag}`)).not.toBeVisible();
  await openChannel(alice, 'general');
  await changeRoles(alice, `Builder ${tag}`);
});

test('a role can be changed and deleted, a channel shows its topic, and Alice chooses who can post there', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  const role = `Helper ${tag}`;
  await openInfo(alice, 'Roles');
  await tap(alice, `Builder ${tag}`);
  await fill(alice.screen.getByRole('textfield').first(), role);
  await alice.screen.keyboard.hide();
  await tap(alice, 'Save role');
  await expect(text(alice, 'Role saved.')).toBeVisible();
  await closeSheet(alice);

  const topic = `About ${tag}. Everything that has no channel of its own goes here, also questions, links and pictures of cats`;
  await openInfo(alice, 'Channel settings');
  await tap(alice, '#general');
  await fill(alice.screen.getByRole('textfield').nth(1), topic);
  await alice.screen.keyboard.hide();
  await tap(alice, 'Moderators');
  await tap(alice, 'Save channel');
  await expect(text(alice, 'Channel settings saved.')).toBeVisible();
  await closeSheet(alice);
  await expect(text(alice, topic)).toBeVisible();
  await openChannel(bob, 'general');
  await expect(text(bob, topic)).toBeVisible({ timeout: 60_000 });
  await expect(text(bob, 'You can’t post in this channel')).toBeVisible();
  await send(alice, `Only from Alice ${tag}`);
  await expect(text(bob, `Only from Alice ${tag}`)).toBeVisible();

  // The role lets Bob manage channels, and so post here. Without it he can't.
  await changeRoles(alice, role);
  await expect(text(bob, 'You can’t post in this channel')).not.toBeVisible({ timeout: 60_000 });
  await send(bob, `Bob as a helper ${tag}`);
  await expect(text(alice, `Bob as a helper ${tag}`)).toBeVisible();
  await openInfo(alice, 'Roles');
  await tap(alice, role);
  await tap(alice, 'Delete role');
  await tap(alice, 'Delete role', true);
  await expect(text(alice, 'Role deleted.')).toBeVisible();
  await closeSheet(alice);
  await expect(text(bob, 'You can’t post in this channel')).toBeVisible({ timeout: 60_000 });

  await openInfo(alice, 'Channel settings');
  await tap(alice, '#general');
  await tap(alice, 'Everyone');
  await tap(alice, 'Save channel');
  await expect(text(alice, 'Channel settings saved.')).toBeVisible();
  await closeSheet(alice);
  await expect(text(bob, 'You can’t post in this channel')).not.toBeVisible({ timeout: 60_000 });
  await send(bob, `Everyone again ${tag}`);
  await expect(text(alice, `Everyone again ${tag}`)).toBeVisible();
});
