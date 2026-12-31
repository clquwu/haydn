import { expect } from './support/phones';
import { createAccount, openChat, openTab, send, text } from './support/haydn';
import { readWords, restoreFrom } from './support/restore';
import { befriend, startOver, test } from './support/three';

/*
 * Bob's words are used on a third phone while his own is still on. The chat goes on there, his own phone says so clearly and
 * gets nothing any more. Whoever has a phone that isn't on the newest list gets no further than this. With `records-soon`.
 */
startOver();

const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const MINUTE = 60_000;
const tag = Date.now().toString(36).slice(-4);

test('a chat goes on with the newest phone only, and the one before says so', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(20 * MINUTE);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await send(bob, `First ${tag}`);
  await expect(text(alice, `First ${tag}`)).toBeVisible({ timeout: MINUTE });
  const words = await readWords(bob);
  await new Promise((done) => setTimeout(done, 20_000));

  await restoreFrom(carol, 'Bob', words, RELAY);
  await openTab(carol, 'Chats');
  await text(carol, 'Alice').first().tap();
  await send(carol, `From the third phone ${tag}`);
  await openChat(alice, 'Bob');
  await expect(text(alice, `From the third phone ${tag}`)).toBeVisible({ timeout: 5 * MINUTE });
  await expect(text(alice, 'Bob set up Haydn on a new phone.')).toBeVisible();

  await openTab(bob, 'Chats');
  await expect(text(bob, /^Your account was set up on another phone/)).toBeVisible({ timeout: 5 * MINUTE });
  await send(alice, `Only for the newest ${tag}`);
  await expect(text(carol, `Only for the newest ${tag}`)).toBeVisible({ timeout: MINUTE });
  await text(bob, 'Alice').first().tap();
  await expect(text(bob, 'Your account is on another phone now')).toBeVisible();
  await new Promise((done) => setTimeout(done, 45_000));
  await expect(text(bob, `Only for the newest ${tag}`)).not.toBeVisible();
});
