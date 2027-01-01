import { expect, test } from './support/phones';
import { fill, openChannel, openTab, send, servers, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';

// Needs the chat from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts. It replaces Bob's phone.
test.describe.configure({ mode: 'serial' });
test.skip(!!process.env.HAYDN_HUB_URL && !process.env.HAYDN_LOCAL_HTTPS, 'Only the local servers can be paused.');
test.afterAll(() => { for (const hub of ['space', 'space2']) servers('resume', hub); });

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
  await new Promise((done) => setTimeout(done, 75_000));

  emptyPhone(bob);
  // Over https the Space is on both hubs.
  for (const hub of ['space', 'space2']) servers('pause', hub);
  await restoreFrom(bob, 'Bob', words, RELAY);
  await openTab(bob, 'You');
  await expect(text(bob, new RegExp(`@${username}`)).first()).toBeVisible({ timeout: 60_000 });

  await openTab(bob, 'Spaces');
  const waiting = text(bob, /^Space on /).first();
  // Without any Space there is no Add, but a row of its own for those that wait.
  await text(bob, 'Add').or(text(bob, /^Spaces from your backup/)).first().tap({ timeout: 60_000 });
  await waiting.tap({ timeout: 60_000 });
  await text(bob, 'Try again').first().tap();
  await expect(text(bob, /Haydn tries again later\.$/).last()).toBeVisible({ timeout: 60_000 });
  for (const hub of ['space', 'space2']) servers('resume', hub);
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

test('the chat goes on with the new phone without a tap', async ({ phones: { alice, bob } }) => {
  test.setTimeout(480_000);
  await openTab(alice, 'Chats');
  await text(alice, 'Bob').first().tap();
  await expect(text(alice, 'Bob set up Haydn on a new phone.').last()).toBeVisible({ timeout: 300_000 });
  await send(alice, `Welcome back ${tag}`);
  await openTab(bob, 'Chats');
  await text(bob, 'Alice').first().tap();
  await expect(text(bob, `Welcome back ${tag}`)).toBeVisible({ timeout: 60_000 });
  await send(bob, `Same person ${tag}`);
  await expect(text(alice, `Same person ${tag}`)).toBeVisible();
});

test('a group goes on once its maker has a new phone', async ({ phones: { alice, bob } }) => {
  test.setTimeout(480_000);
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Chats');
    await text(phone, group).first().tap();
  }
  await expect(text(alice, `From the owner ${tag}`)).toBeVisible();
  await expect(text(alice, 'Bob set up Haydn on a new phone. This group goes on there.')).toBeVisible({ timeout: 300_000 });
  await expect(text(bob, /^You set up Haydn on a new phone\. In this group/)).toBeVisible();
  await send(bob, `Still mine ${tag}`);
  await expect(text(alice, `Still mine ${tag}`)).toBeVisible({ timeout: 60_000 });
  await send(alice, `Still in it ${tag}`);
  await expect(text(bob, `Still in it ${tag}`)).toBeVisible({ timeout: 60_000 });
});
