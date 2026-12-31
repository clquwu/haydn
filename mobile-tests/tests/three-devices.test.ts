import { expect } from './support/phones';
import { createAccount, inviteLink, openChat, openTab, send, text } from './support/haydn';
import { backUp, emptyPhone, readWords, restoreFrom } from './support/restore';
import { befriend, startOver, test } from './support/three';

startOver();

const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
let words = '';

// Alice's account is on two phones, Alice's and Carol's. Bob writes to it.
test('an account on two phones keeps the chats of both', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(420_000);
  await createAccount(alice, 'Alice');
  words = await readWords(alice);
  await wait(12);
  // Not the lost phone's replacement: the first one goes on working.
  await restoreFrom(carol, 'Alice', words, RELAY, false, false);
  await befriend(alice, bob, 'Bob');
  await openChat(bob, 'Alice');
  await send(bob, 'To the first phone');
  await expect(text(alice, 'To the first phone')).toBeVisible();

  // The second phone makes a chat of its own with Bob.
  await openTab(carol, 'Chats');
  await carol.screen.getByLabel('New chat').tap();
  await text(carol, 'Create one-time invite').tap();
  await expect(text(carol, 'Copy link')).toBeVisible();
  await openTab(bob, 'Chats');
  await bob.openUrl(await inviteLink(carol));
  await text(bob, /^Send (private )?request$/).tap();
  await text(carol, 'Requests (1)').tap({ timeout: 60_000 });
  await text(carol, 'Accept').tap();
  await expect(text(carol, 'Only people in this chat can read messages')).toBeVisible();
  await send(carol, 'From the second phone');
  await openTab(bob, 'Chats');
  await expect(text(bob, /From the second phone/).first()).toBeVisible({ timeout: 60_000 });

  // Both go on.
  await openChat(alice, 'Bob');
  await send(alice, 'The first still works');
  await expect(text(bob, /The first still works/).first()).toBeVisible({ timeout: 60_000 });
});

test('a third phone restores what both had', async ({ carol, phones: { alice, bob } }) => {
  test.setTimeout(600_000);
  for (const phone of [alice, carol]) await backUp(phone);
  await wait(45);
  emptyPhone(carol);
  await restoreFrom(carol, 'Alice', words, RELAY);
  await expect(text(carol, 'Bob').first()).toBeVisible({ timeout: 90_000 });
  await expect(text(carol, 'Bob')).toHaveCount(2, { timeout: 90_000 });
  // The other phones were removed, so the first one must not go on as if nothing happened.
  await openTab(alice, 'Chats');
  await expect(text(alice, /^Your account was set up on another phone/)).toBeVisible({ timeout: 120_000 });
  await openTab(bob, 'Chats');
  await text(bob, 'Alice').first().tap();
  await expect(text(bob, 'Alice set up Haydn on a new phone.').last()).toBeVisible({ timeout: 300_000 });
});
