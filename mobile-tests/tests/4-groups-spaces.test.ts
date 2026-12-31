import { talks } from './support/calls';
import { expect, test } from './support/phones';
import { fill, openChannel, openChat, openTab, send, servers, text, tapAdd } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const tag = Date.now().toString(36).slice(-4);
const group = `Trip ${tag}`;
const space = `Club ${tag}`;

test('a group chat works in both directions', async ({ phones: { alice, bob } }) => {
  await openTab(alice, 'Chats');
  await openTab(bob, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), group);
  await alice.screen.keyboard.hide();
  await text(alice, 'Bob').last().tap();
  await expect(text(alice, /^1 (of 7 )?selected$/)).toBeVisible();
  await text(alice, 'Create group').last().tap();
  await text(bob, group).first().tap();
  await send(alice, 'Hello group');
  await expect(text(bob, 'Hello group')).toBeVisible();
  await send(bob, 'Hi from Bob');
  await expect(text(alice, 'Hi from Bob')).toBeVisible();
});

test('a group audio call connects', async ({ phones: { alice, bob } }) => {
  await alice.screen.getByLabel('Audio call').tap();
  await bob.screen.getByLabel('Answer with audio').tap();
  await talks(alice);
  await talks(bob);
  await alice.screen.getByLabel('End call').tap();
  // It can end by itself in between.
  if (await bob.screen.getByLabel('End call').isVisible()) await bob.screen.getByLabel('End call').tap({ timeout: 2_000 }).catch(() => {});
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
});

test('a Space can be created, joined and used', async ({ phones: { alice, bob } }) => {
  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), space);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();

  // Haydn blocks screenshots here, so rebuild the link from the ID and code instead of scanning the QR code.
  const id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await alice.screen.getByLabel('Close Invite people').tap();
  await bob.openUrl(`haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`);
  await text(bob, 'Join Space').last().tap();
  await expect(text(bob, '2 members')).toBeVisible();

  await text(alice, 'general').first().tap();
  await text(bob, 'general').first().tap();
  await send(alice, 'Welcome everyone');
  await expect(text(bob, 'Welcome everyone')).toBeVisible();
  await send(bob, 'Thanks Alice');
  await expect(text(alice, 'Thanks Alice')).toBeVisible();
});

test('Space messages can be found by person and by text', async ({ phones: { alice, bob } }) => {
  await expect(text(bob, 'Today').first()).toBeVisible();
  await bob.screen.getByLabel('Search channel').tap();
  await fill(bob.screen.getByRole('textfield').first(), 'alice welc');
  await expect(text(bob, 'Thanks Alice')).not.toBeVisible();
  // A tap ends the search and goes to the message.
  await text(bob, 'Welcome everyone').tap();
  await expect(text(bob, 'Message #general')).toBeVisible();
  await expect(text(bob, 'Welcome everyone')).toBeVisible();
  await expect(text(bob, 'Thanks Alice')).toBeVisible();

  await openChannel(alice, 'announcements');
  await alice.screen.getByLabel('Search channel').tap();
  await fill(alice.screen.getByRole('textfield').first(), 'thanks');
  await expect(text(alice, 'No matches')).toBeVisible();
  await text(alice, 'Whole Space').tap();
  await expect(text(alice, 'Thanks Alice')).toBeVisible();
  await text(alice, 'Thanks Alice').tap();
  await expect(text(alice, 'Message #general')).toBeVisible();
});

test('a private vault carries encrypted messages', async ({ phones: { alice, bob } }) => {
  await openChannel(alice, 'core-vault');
  await text(alice, 'Activate encrypted vault').first().tap();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Activate encrypted vault').last().tap();
  await expect(text(alice, 'Private vault · Encrypted')).toBeVisible();
  await openChannel(bob, 'core-vault');
  // Bob decides, because the hub could have made up the channel.
  await text(bob, 'Use this group').tap();
  await expect(text(bob, 'Private vault · Encrypted')).toBeVisible();
  await send(alice, 'Secret plans');
  await expect(text(bob, 'Secret plans')).toBeVisible();
  await send(bob, 'Understood');
  await expect(text(alice, 'Understood')).toBeVisible();
  // Read in Spaces is read in Chats too.
  await openTab(bob, 'Chats');
  await expect(text(bob, /core-vault/).first()).toBeVisible();
  await expect(text(bob, /unread message/)).not.toBeVisible();
});

test('two people can talk in a voice channel', async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    // Voice channels are joined from the channel list, which stays open.
    await openTab(phone, 'Spaces');
    await text(phone, 'town-hall').first().tap();
  }
  await expect(text(alice, /1 peer/)).toBeVisible();
  await expect(text(bob, /1 peer/)).toBeVisible();
  await expect(text(alice, 'Muted')).toHaveCount(2);
  await bob.screen.getByLabel('Unmute').tap();
  await expect(text(alice, 'Muted')).toHaveCount(1);
  for (const phone of [bob, alice]) {
    await phone.screen.getByLabel('Leave voice channel').tap();
    await expect(text(phone, 'Voice connected')).not.toBeVisible();
  }
});

test('a Space server that stops answering does not hold up chats', async ({ phones: { alice, bob } }) => {
  test.skip(!!process.env.HAYDN_HUB_URL && !process.env.HAYDN_LOCAL_HTTPS, 'Only the local server can be paused.');
  await openTab(bob, 'Chats');
  await openChat(bob, group);
  await openTab(alice, 'Spaces');
  servers('pause', 'space');
  try {
    await text(alice, 'announcements').first().tap();
    await openTab(alice, 'Chats');
    await openChat(alice, group);
    await send(alice, `Not held up ${tag}`);
    await expect(text(bob, `Not held up ${tag}`)).toBeVisible({ timeout: 8_000 });
  } finally {
    servers('resume', 'space');
  }
});
