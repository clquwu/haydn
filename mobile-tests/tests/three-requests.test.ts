import { expect, type Phone } from './support/phones';
import { APP } from './support/phones';
import { adb, createAccount, field, fill, openChat, openTab, inviteLink, send, settingsRow, text } from './support/haydn';
import { befriend, startOver, test } from './support/three';

startOver();

const username = `req${Date.now().toString(36).slice(-5)}`;

async function publish(phone: Phone, name: string) {
  await openTab(phone, 'You');
  await text(phone, 'Username').first().tap();
  await fill(phone.screen.getByRole('textfield').last(), name);
  await phone.screen.keyboard.hide();
  await text(phone, /^Publish/).last().tap();
}

async function askByUsername(phone: Phone, name: string) {
  await openTab(phone, 'Chats');
  await phone.screen.getByLabel('New chat').tap();
  await text(phone, 'Join').first().tap();
  await fill(field(phone, 0), `@${name}`);
  await phone.screen.keyboard.hide();
  await text(phone, `Send request to @${name}`).tap();
  await expect(phone.screen.getByLabel('New chat')).toBeVisible();
}

/** Answers the only request with `button`. Asking again must then not bring it back. */
async function turnDown(phone: Phone, asker: Phone, name: string, button: 'Decline' | 'Block') {
  await openTab(phone, 'Chats');
  await askByUsername(asker, name);
  await text(phone, '1 contact request').tap({ timeout: 45_000 });
  await text(phone, button).tap();
  await expect(text(phone, button)).not.toBeVisible();
  await openTab(phone, 'Chats');
  await askByUsername(asker, name);
  await new Promise((done) => setTimeout(done, 12_000));
  await expect(text(phone, '1 contact request')).not.toBeVisible();
}

test('a username can be taken only once', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(200_000);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  await createAccount(carol, 'Carol');
  await publish(alice, username);
  await expect(text(alice, new RegExp(`@${username}`)).first()).toBeVisible();
  await publish(bob, username);
  await expect(text(bob, /is taken/).first()).toBeVisible();
});

test('a failed change keeps the username you have', async ({ carol }) => {
  await publish(carol, `${username}c`);
  await expect(text(carol, new RegExp(`Active: @${username}c`)).first()).toBeVisible();
  await fill(carol.screen.getByRole('textfield').last(), username);
  await carol.screen.keyboard.hide();
  await text(carol, 'Update username').tap();
  await expect(text(carol, /is taken/).first()).toBeVisible();
  // Long enough for a sync, which used to delete the old one.
  await new Promise((done) => setTimeout(done, 10_000));
  await expect(text(carol, new RegExp(`Active: @${username}c`)).first()).toBeVisible();
});

test('a declined request does not come back', async ({ phones: { alice }, carol }) => {
  test.setTimeout(150_000);
  await turnDown(alice, carol, username, 'Decline');
});

test('a blocked person can’t ask again', async ({ phones: { bob }, carol }) => {
  test.setTimeout(150_000);
  await turnDown(carol, bob, `${username}c`, 'Block');
});

test('after unblocking, they can ask again', async ({ phones: { bob }, carol }) => {
  test.setTimeout(150_000);
  await (await settingsRow(carol, 'Blocked people')).tap();
  await carol.screen.getByLabel('Unblock Bob').tap();
  await expect(text(carol, 'Bob is no longer blocked.')).toBeVisible();
  await expect(carol.screen.getByLabel('Unblock Bob')).not.toBeVisible();
  await carol.screen.getByLabel('Close Blocked people').tap();
  // Their server hears of it right away.
  await new Promise((done) => setTimeout(done, 4_000));
  await openTab(carol, 'Chats');
  await askByUsername(bob, `${username}c`);
  await text(carol, '1 contact request').tap({ timeout: 45_000 });
  await text(carol, 'Decline').tap();
  await expect(text(carol, 'Decline')).not.toBeVisible();
  await openTab(carol, 'Chats');
});

test('an invite link works for one person only', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(150_000);
  await openTab(bob, 'Chats');
  await bob.screen.getByLabel('New chat').tap();
  await text(bob, 'Create one-time invite').tap();
  await expect(text(bob, 'Copy link')).toBeVisible();
  const link = await inviteLink(bob);
  await openTab(bob, 'Chats');
  await carol.openUrl(link);
  await text(carol, /^Send (private )?request$/).tap();
  await text(bob, '1 contact request').tap({ timeout: 45_000 });
  await text(bob, 'Accept').tap();
  await expect(text(bob, 'Only people in this chat can read messages')).toBeVisible();

  await alice.openUrl(link);
  await text(alice, /^Send (private )?request$/).tap();
  await expect(text(alice, /expired|no longer available|already used/i).first()).toBeVisible();
  await openTab(alice, 'Chats');
});

test('someone who calls during a call is listed as missed, and the call goes on', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(120_000);
  const timer = /^\d\d:\d\d$/;
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await alice.screen.getByLabel('Audio call').tap();
  await bob.screen.getByLabel('Answer with audio').tap();
  await expect(text(bob, timer)).toBeVisible();
  await openChat(carol, 'Bob');
  await carol.screen.getByLabel('Audio call').tap();
  await new Promise((done) => setTimeout(done, 8_000));
  await expect(text(bob, timer)).toBeVisible();
  await expect(text(alice, timer)).toBeVisible();
  await carol.screen.getByLabel('End call').tap();
  await alice.screen.getByLabel('End call').tap();
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
  await openTab(bob, 'Chats');
  await expect(text(bob, /Missed audio call/).first()).toBeVisible();
});

test('a chat can be archived and started again with the same person', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await openChat(bob, 'Alice');
  await send(bob, 'Before archiving');
  await bob.screen.keyboard.hide();
  await bob.screen.getByLabel('Chat info').tap();
  await text(bob, 'Archive this chat and stop sending here').scrollIntoViewIfNeeded();
  await text(bob, 'Archive this chat and stop sending here').tap();
  await expect(bob.screen.getByLabel('Attach photo or file')).not.toBeVisible();
  await openTab(bob, 'Chats');

  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await expect(text(alice, 'Copy link')).toBeVisible();
  await bob.openUrl(await inviteLink(alice));
  await text(bob, /^Send (private )?request$/).tap();
  await text(alice, 'Requests (1)').tap({ timeout: 45_000 });
  await text(alice, 'Accept').tap();
  await expect(text(alice, 'Only people in this chat can read messages')).toBeVisible();
  await send(alice, 'A fresh start');
  await openTab(bob, 'Chats');
  await text(bob, 'A fresh start').first().tap({ timeout: 45_000 });
  await send(bob, 'Hello again');
  await expect(text(alice, 'Hello again')).toBeVisible();

  // Everything is still there after a restart.
  adb(bob, 'shell', 'am', 'force-stop', APP);
  await bob.launchApp(APP);
  await expect(text(bob, /Hello again$/).first()).toBeVisible();
});
