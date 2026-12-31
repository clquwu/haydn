import { expect, test, type Phone } from './support/phones';
import { adb, fill, openActions, openChannel, openTab, send, tapAction, tapInSheet, text } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, which Alice owns and Bob has joined, without a role.
const tag = Date.now().toString(36).slice(-4);
test.describe.configure({ mode: 'serial' });

async function tap(phone: Phone, label: string | RegExp, last = false) {
  await tapInSheet(phone, last ? text(phone, label).last() : text(phone, label).first());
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

test.beforeAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
  }
});

test('somebody in timeout can read but not post, until it ends', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openInfo(alice, 'Members');
  await tap(alice, 'Bob');
  await tap(alice, 'Timeout');
  await text(alice, '1 hour').tap();
  await text(alice, 'Start timeout').tap();
  await expect(text(alice, 'Timeout started.')).toBeVisible();
  await closeSheet(alice);

  await send(alice, `Calm down ${tag}`);
  await expect(text(bob, `Calm down ${tag}`)).toBeVisible();
  await fill(bob.screen.getByRole('textfield').last(), `Never ${tag}`);
  await bob.screen.getByLabel('Send message').tap();
  await expect(text(bob, /A moderator put you in timeout\. You can read, and post again in (59|60) minutes\./).first()).toBeVisible();
  await expect(text(alice, `Never ${tag}`)).not.toBeVisible();

  await openInfo(alice, 'Members');
  await tap(alice, 'Bob');
  await text(alice, /^In timeout until/).scrollIntoViewIfNeeded();
  await expect(text(alice, /^In timeout until/)).toBeVisible();
  await tap(alice, 'End timeout');
  await expect(text(alice, 'Timeout ended.')).toBeVisible();
  await closeSheet(alice);
  await send(bob, `Sorry ${tag}`);
  await expect(text(alice, `Sorry ${tag}`)).toBeVisible();
});

test('a reported message reaches the moderators, who can delete it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await send(alice, `Something bad ${tag}`);
  await expect(text(bob, `Something bad ${tag}`)).toBeVisible();
  await openActions(bob, `Something bad ${tag}`);
  await tapAction(bob, 'Report message');
  await expect(text(bob, 'Report message?')).toBeVisible();
  await fill(bob.screen.getByRole('textfield').last(), `Rude ${tag}`);
  await bob.screen.keyboard.hide();
  await text(bob, 'Report').last().tap();
  await expect(text(bob, 'Report message?')).not.toBeVisible();

  await openInfo(alice, 'Reports');
  // On a small screen they are further down.
  for (const line of [text(alice, `Something bad ${tag}`).last(), text(alice, new RegExp(`Rude ${tag}`)).first()]) {
    await line.scrollIntoViewIfNeeded();
    await expect(line).toBeVisible();
  }
  await tap(alice, 'Delete reported message');
  await expect(text(alice, 'Message deleted.')).toBeVisible();
  await expect(text(alice, 'Nothing was reported.')).toBeVisible();
  await tap(alice, 'Moderation log');
  for (const line of [/closed a report about/, /ended the timeout of Bob/, /put Bob in timeout for 1 hour/]) {
    await text(alice, line).first().scrollIntoViewIfNeeded();
    await expect(text(alice, line).first()).toBeVisible();
  }
  await closeSheet(alice);
  await expect(text(bob, `Something bad ${tag}`)).not.toBeVisible();
});

test('an invite that ends can be made and taken back', async ({ phones: { alice } }) => {
  await alice.screen.keyboard.hide();
  const channels = alice.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await text(alice, 'Invite').first().tap();
  await tap(alice, 'Invites that end');
  await tap(alice, 'Only for one person');
  await tap(alice, 'Create invite that ends');
  await expect(text(alice, 'Invite created.')).toBeVisible();
  const row = text(alice, /^Ends .* · for 1 person$/).first();
  await row.scrollIntoViewIfNeeded();
  await expect(row).toBeVisible();
  await alice.screen.getByLabel('End invite.', { exact: false }).first().tap();
  await expect(text(alice, 'Invite ended.')).toBeVisible();
  await expect(text(alice, /^Ends .* · for 1 person$/)).not.toBeVisible();
  await closeSheet(alice);
});
