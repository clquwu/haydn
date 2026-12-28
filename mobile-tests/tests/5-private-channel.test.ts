import { expect, test, type Phone } from './support/phones';
import { adb, fill, openChannel, openTab, send, text } from './support/haydn';

// Needs the Space that Alice made in 4-groups-spaces.test.ts and Bob joined.
const tag = Date.now().toString(36).slice(-4);
const [role, desk] = [`Crew ${tag}`, `desk-${tag}`];
test.describe.configure({ mode: 'serial' });

async function tap(phone: Phone, label: string, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  await found.scrollIntoViewIfNeeded();
  await found.tap();
}

async function openInfo(phone: Phone, section: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').tap();
  await expect(text(phone, 'Roles').first()).toBeVisible();
  await tap(phone, section);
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

async function changeRoleOfBob(alice: Phone) {
  await openInfo(alice, 'Members');
  await tap(alice, 'Bob');
  await tap(alice, role, true);
  await tap(alice, 'Save roles');
  await expect(text(alice, 'Roles saved.')).toBeVisible();
  await closeSheet(alice);
}

test.beforeAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
  }
});

test('a channel for one role opens and closes with it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await openInfo(alice, 'Roles');
  await fill(alice.screen.getByRole('textfield').first(), role);
  await alice.screen.keyboard.hide();
  await tap(alice, 'Create role');
  await expect(text(alice, 'Role created. Open Members to assign it.')).toBeVisible();
  await closeSheet(alice);

  await showChannels(alice);
  await alice.screen.getByLabel('Create channel').tap();
  await fill(alice.screen.getByRole('textfield').first(), desk);
  await alice.screen.keyboard.hide();
  await tap(alice, role);
  await expect(text(alice, /^Only people with these roles, and admins/)).toBeVisible();
  await tap(alice, 'Create Channel', true);
  await showChannels(alice);
  await openChannel(alice, desk);
  await send(alice, `Behind the door ${tag}`);

  // Once Bob's phone knows the new settings, it still doesn't show the channel.
  await openChannel(alice, 'general');
  await send(alice, `In the open ${tag}`);
  await expect(text(bob, `In the open ${tag}`)).toBeVisible();
  await showChannels(bob);
  await new Promise((done) => setTimeout(done, 10_000));
  await expect(text(bob, desk)).not.toBeVisible();

  await changeRoleOfBob(alice);
  await expect(text(bob, desk).first()).toBeVisible({ timeout: 60_000 });
  await openChannel(bob, desk);
  await expect(text(bob, `Behind the door ${tag}`)).toBeVisible();
  await send(bob, `Bob is in ${tag}`);
  await openChannel(alice, desk);
  await expect(text(alice, `Bob is in ${tag}`)).toBeVisible();

  // Taken away while he has it open.
  await openChannel(alice, 'general');
  await changeRoleOfBob(alice);
  await expect(text(bob, `Behind the door ${tag}`)).not.toBeVisible({ timeout: 60_000 });
  await showChannels(bob);
  await expect(text(bob, desk)).not.toBeVisible();
});

test('it can be opened for everyone', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await openInfo(alice, 'Channel settings');
  await tap(alice, `#${desk}`);
  await tap(alice, 'Everyone here');
  await tap(alice, 'Save channel');
  await expect(text(alice, 'Channel settings saved.')).toBeVisible();
  await closeSheet(alice);
  await showChannels(bob);
  await openChannel(bob, desk);
  await expect(text(bob, `Behind the door ${tag}`)).toBeVisible();
});
