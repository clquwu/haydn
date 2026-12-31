import { expect, test } from './support/phones';
import { fill, openChat, openTab, send, text } from './support/haydn';
import { backUp, emptyPhone, readWords, restoreFrom } from './support/restore';

// Needs the chat from 1-chat.test.ts, and replaces Bob's phone. So it belongs at the end.
const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const tag = Date.now().toString(36).slice(-4);
const group = `Again ${tag}`;

test('somebody with a new phone comes back into a group without a tap by its maker', async ({ phones: { alice, bob } }) => {
  test.setTimeout(900_000);
  await openChat(alice, 'Bob');
  await alice.screen.getByLabel('Chat info').tap();
  await text(alice, /^\d{5}( |\n|\d{5})+$/).scrollIntoViewIfNeeded();
  if (await text(alice, 'The codes are the same').isVisible()) await text(alice, 'The codes are the same').tap();
  await expect(text(alice, /^You checked this code/)).toBeVisible();
  await alice.screen.getByLabel('Close chat info').tap();

  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), group);
  await alice.screen.keyboard.hide();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Create group').last().tap();
  await openChat(bob, group);
  await send(alice, `Before ${tag}`);
  await expect(text(bob, `Before ${tag}`)).toBeVisible();
  await backUp(bob);

  const words = await readWords(bob);
  // The contact list goes to the servers soon in this build, and nothing on screen says when.
  await new Promise((done) => setTimeout(done, 15_000));
  emptyPhone(bob);
  await restoreFrom(bob, 'Bob', words, RELAY);
  await openTab(bob, 'Chats');
  await text(bob, group).first().tap();
  await expect(text(bob, `Before ${tag}`)).toBeVisible();

  // Nobody taps anything on Alice's phone, and Bob's comes back into the group by itself.
  await openChat(alice, 'Bob');
  await expect(text(alice, 'Bob set up Haydn on a new phone.')).toBeVisible({ timeout: 300_000 });
  // It isn't marked as checked, although the code is the same.
  await expect(text(alice, 'New phone, not checked yet')).toBeVisible();
  await alice.screen.getByLabel('Chat info').tap();
  await text(alice, 'I asked, it’s really Bob').scrollIntoViewIfNeeded();
  await expect(text(alice, /^You checked this code/)).not.toBeVisible();
  await text(alice, 'I asked, it’s really Bob').tap();
  await expect(text(alice, /^You checked this code/)).toBeVisible();
  await alice.screen.getByLabel('Close chat info').tap();
  await expect(text(alice, 'New phone, not checked yet')).not.toBeVisible();

  await openTab(alice, 'Chats');
  await openChat(alice, group);
  await expect(text(alice, /^Bob has a new phone and is in again once your chat with them is set up there/)).toBeVisible();
  await expect(text(bob, /^You’re in this group again/)).toBeVisible({ timeout: 180_000 });
  await send(alice, `Welcome back ${tag}`);
  await expect(text(bob, `Welcome back ${tag}`)).toBeVisible({ timeout: 90_000 });
  await expect(text(bob, `Before ${tag}`)).toBeVisible();
  await send(bob, `Thanks ${tag}`);
  await expect(text(alice, `Thanks ${tag}`)).toBeVisible();
});
