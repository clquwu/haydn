import { expect, test } from './support/phones';
import { fill, inviteLink, openChannel, openTab, send, servers, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';

// Needs the chat from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts. It replaces Bob's phone.
test.describe.configure({ mode: 'serial' });
test.skip(!!process.env.HAYDN_HUB_URL, 'Only the local servers can be paused.');
test.afterAll(() => servers('resume', 'space'));

const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const tag = Date.now().toString(36).slice(-4);
const username = `bob_${tag}`;
const group = `Owned ${tag}`;

test('a restore while the Space server is off brings the Space back later, and the username at once', async ({ phones: { alice, bob } }) => {
  test.setTimeout(360_000);
  // Bob owns this group, for the last test.
  await openTab(bob, 'Chats');
  await bob.screen.getByLabel('New chat').tap();
  await text(bob, 'New group').first().tap();
  await fill(bob.screen.getByRole('textfield').first(), group);
  await bob.screen.keyboard.hide();
  await text(bob, 'Alice').last().tap();
  await text(bob, 'Create group').last().tap();
  await openTab(alice, 'Chats');
  await text(alice, group).first().tap();
  await send(bob, `From the owner ${tag}`);
  await expect(text(alice, `From the owner ${tag}`)).toBeVisible();

  await openTab(bob, 'You');
  await text(bob, 'Username').first().tap();
  await fill(bob.screen.getByRole('textfield').last(), username);
  await bob.screen.keyboard.hide();
  await text(bob, /^(Publish|Update) username|^Publish/).last().tap();
  await expect(text(bob, new RegExp(`@${username}`)).first()).toBeVisible();
  const words = await readWords(bob);
  // The recovery directory uploads on the next sync, and nothing on screen says when.
  await new Promise((done) => setTimeout(done, 12_000));

  emptyPhone(bob);
  servers('pause', 'space');
  await restoreFrom(bob, 'Bob', words, RELAY);
  await openTab(bob, 'You');
  await expect(text(bob, new RegExp(`@${username}`)).first()).toBeVisible({ timeout: 60_000 });

  await openTab(bob, 'Spaces');
  const waiting = text(bob, /^Space on /).first();
  // Without any Space there is no Add, but a row of its own for those that wait.
  await text(bob, 'Add').or(text(bob, /^Spaces from your backup/)).first().tap({ timeout: 60_000 });
  await waiting.tap({ timeout: 60_000 });
  await text(bob, 'Try again').first().tap();
  await expect(text(bob, 'The server still doesn’t answer. Haydn tries again later.')).toBeVisible({ timeout: 60_000 });
  servers('resume', 'space');
  await expect.poll(async () => {
    if (await text(bob, 'Try again').first().isVisible()) await text(bob, 'Try again').first().tap().catch(() => {});
    await new Promise((done) => setTimeout(done, 3_000));
    return waiting.isVisible();
  }, { timeout: 90_000 }).toBe(false);
  await openTab(bob, 'Spaces');
  await expect(text(bob, 'general').first()).toBeVisible();
  await openTab(alice, 'Spaces');
  for (const phone of [alice, bob]) await openChannel(phone, 'general');
  await send(bob, `Restored ${tag}`);
  await expect(text(alice, `Restored ${tag}`)).toBeVisible({ timeout: 60_000 });
});

test('after "Device changed", a new chat replaces the old one', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(alice, 'Chats');
  await text(alice, 'Bob').first().tap();
  await expect(text(alice, 'Device changed. Sending paused')).toBeVisible({ timeout: 90_000 });
  await alice.screen.getByLabel('Chat info').tap();
  await text(alice, 'Start a new chat').scrollIntoViewIfNeeded();
  await text(alice, 'Start a new chat').first().tap();
  if (await text(alice, 'Create one-time invite').isVisible()) await text(alice, 'Create one-time invite').tap();
  const link = await inviteLink(alice);
  await openTab(bob, 'Chats');
  await bob.openUrl(link);
  await text(bob, /^Send (private )?request$/).tap();
  await text(alice, /^(Requests \(1\)|1 contact request)$/).first().tap({ timeout: 60_000 });
  await text(alice, 'Accept').tap();
  await expect(text(alice, 'Only people in this chat can read messages')).toBeVisible();
  await send(alice, `Welcome back ${tag}`);
  await openTab(bob, 'Chats');
  await text(bob, `Welcome back ${tag}`).first().tap({ timeout: 60_000 });
  await send(bob, `Same person ${tag}`);
  await expect(text(alice, `Same person ${tag}`)).toBeVisible();
});

test('nothing written in a group whose owner lost the phone gets lost unseen', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await openTab(alice, 'Chats');
  await text(alice, group).first().tap();
  await expect(text(alice, `From the owner ${tag}`)).toBeVisible();
  await alice.screen.keyboard.hide();
  // Either the group can only be read, or what is written there reaches the owner's new phone.
  if (!(await alice.screen.getByLabel('Attach photo or file').isVisible())) return;
  await fill(alice.screen.getByRole('textfield').last(), `To the owner ${tag}`);
  await alice.screen.getByLabel('Send message').tap();
  await new Promise((done) => setTimeout(done, 20_000));
  if (!(await alice.screen.getByLabel('Attach photo or file').isVisible())) return;
  await openTab(bob, 'Chats');
  await text(bob, group).first().tap();
  await expect(text(bob, `To the owner ${tag}`)).toBeVisible();
});
