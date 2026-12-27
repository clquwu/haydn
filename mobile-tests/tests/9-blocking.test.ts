import { expect, test } from './support/phones';
import { notifications, openChat, openTab, send, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts, and ends it.
const tag = Date.now().toString(36).slice(-4);

test('nothing arrives from somebody who is blocked', async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await bob.screen.keyboard.hide();
  await bob.screen.getByLabel('Chat info').tap();
  await text(bob, 'Block Alice').scrollIntoViewIfNeeded();
  await text(bob, 'Block Alice').tap();
  await expect(text(bob, 'Block Alice?')).toBeVisible();
  await text(bob, 'Block').last().tap();
  await expect(bob.screen.getByLabel('Attach photo or file')).not.toBeVisible();

  await send(alice, `Unwanted ${tag}`);
  await new Promise((next) => setTimeout(next, 10_000));
  await expect(text(bob, `Unwanted ${tag}`)).not.toBeVisible();
  await openTab(bob, 'Chats');
  await expect(text(bob, /unread message/)).not.toBeVisible();
  expect(notifications(bob)).not.toContain('new messages');

  // Alice isn't told. Unblocking doesn't open the chat again.
  await expect(text(alice, `Unwanted ${tag}`)).toBeVisible();
  await text(bob, 'Alice').first().tap();
  await bob.screen.getByLabel('Chat info').tap();
  await text(bob, 'Unblock Alice').scrollIntoViewIfNeeded();
  await text(bob, 'Unblock Alice').tap();
  await expect(bob.screen.getByLabel('Attach photo or file')).not.toBeVisible();
});
