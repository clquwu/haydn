import { APP, expect, test } from './support/phones';
import { adb, field, fill, notifications, openChat, openTab, send, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts, and ends it.
test.describe.configure({ mode: 'serial' });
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

test('somebody who is blocked asks again by username, and neither of the two sees anything of it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  const name = `blocks_${tag}`;
  await openTab(bob, 'You');
  await text(bob, 'Username').first().tap();
  await fill(bob.screen.getByRole('textfield').last(), name);
  await bob.screen.keyboard.hide();
  await text(bob, /^(Publish|Update)/).last().tap();
  await expect(text(bob, `Active: @${name}`).first()).toBeVisible({ timeout: 60_000 });
  await openTab(bob, 'Chats');
  await text(bob, 'Alice').first().tap();
  await bob.screen.getByLabel('Chat info').tap();
  await text(bob, 'Block Alice').scrollIntoViewIfNeeded();
  await text(bob, 'Block Alice').tap();
  await expect(text(bob, 'Block Alice?')).toBeVisible();
  await text(bob, 'Block').last().tap();
  await openTab(bob, 'Chats');

  // Otherwise her app opens the chat that she still has.
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await alice.screen.getByLabel('Chat info').tap();
  await text(alice, 'Archive this chat and stop sending here').scrollIntoViewIfNeeded();
  await text(alice, 'Archive this chat and stop sending here').tap();
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Join').first().tap();
  await fill(field(alice), `@${name}`);
  await alice.screen.keyboard.hide();
  await text(alice, `Send request to @${name}`).tap();
  await expect(alice.screen.getByLabel('New chat')).toBeVisible();

  // Longer than a request usually takes, with the app open and with it in the background.
  await new Promise((next) => setTimeout(next, 45_000));
  await expect(text(bob, /contact request|^Requests/)).not.toBeVisible();
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await new Promise((next) => setTimeout(next, 30_000));
  expect(notifications(bob)).not.toMatch(/request|Alice/);
  await bob.launchApp(APP);
  await openTab(bob, 'Chats');
  await bob.screen.getByLabel('New chat').tap();
  await expect(text(bob, /^Requests \(/)).toHaveCount(0);

  // Alice's phone says the same as with somebody who hasn't answered yet, also after a start.
  await alice.terminateApp(APP);
  await alice.launchApp(APP);
  await openTab(alice, 'Chats');
  await new Promise((next) => setTimeout(next, 20_000));
  await expect(text(alice, /blocked|declined|refused|turned down/i)).not.toBeVisible();
});
