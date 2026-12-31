import { expect, test } from './support/phones';
import { createAccount, field, fill, openTab, send, startOver, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';

// Empties the app on both phones and leaves a chat between Alice and Bob.
const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const username = `found_${Date.now().toString(36).slice(-4)}`;
test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));

test('a request to a username reaches the phone the account was restored on', async ({ phones: { alice, bob } }) => {
  test.setTimeout(480_000);
  await createAccount(bob, 'Bob');
  await openTab(bob, 'You');
  await text(bob, 'Username').first().tap();
  await fill(bob.screen.getByRole('textfield').last(), username);
  await bob.screen.keyboard.hide();
  await text(bob, /^Publish/).last().tap();
  await expect(text(bob, `Active: @${username}`).first()).toBeVisible();
  const words = await readWords(bob);
  // The contact list is saved up to 50 s after a change.
  await new Promise((done) => setTimeout(done, 75_000));
  emptyPhone(bob);
  await restoreFrom(bob, 'Bob', words, RELAY);
  await openTab(bob, 'You');
  await expect(text(bob, new RegExp(`@${username}`)).first()).toBeVisible({ timeout: 60_000 });
  await openTab(bob, 'Chats');

  await createAccount(alice, 'Alice');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Join').first().tap();
  await fill(field(alice, 0), `@${username}`);
  await alice.screen.keyboard.hide();
  // The new phone has to sign the username first.
  await expect.poll(async () => {
    const ask = text(alice, `Send request to @${username}`);
    if (await ask.isVisible()) await ask.tap();
    await new Promise((done) => setTimeout(done, 3_000));
    return alice.screen.getByLabel('New chat').isVisible();
  }, { timeout: 90_000 }).toBe(true);
  await text(bob, '1 contact request').tap({ timeout: 60_000 });
  await text(bob, 'Accept').tap();
  await expect(text(bob, 'Only people in this chat can read messages')).toBeVisible();
  await send(bob, 'The restored phone answers');
  await openTab(alice, 'Chats');
  await expect(text(alice, /The restored phone answers/).first()).toBeVisible({ timeout: 60_000 });
});
