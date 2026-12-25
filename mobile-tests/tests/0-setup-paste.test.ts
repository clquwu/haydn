import { APP, expect, test } from './support/phones';
import { createAccount, field, fill, inviteLink, openTab, send, setupStep, startOver, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';

// Empties the app on both phones and leaves a chat between Alice and Bob.
const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));

test('an invite typed before a restore sends nothing, and an opened one comes up after it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(420_000);
  await createAccount(bob, 'Bob');
  const words = await readWords(bob);
  await wait(12);
  await createAccount(alice, 'Alice');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  const link = await inviteLink(alice);

  emptyPhone(bob);
  await bob.launchApp(APP);
  await setupStep(bob, 'Create account', 'What’s your name?');
  await fill(field(bob, 0), 'Bob');
  await setupStep(bob, 'Continue', 'Choose a username');
  await setupStep(bob, 'Skip', 'Got an invite?');
  await fill(field(bob, 0), link);
  await fill(field(bob, 1), 'Never sent');
  await bob.screen.keyboard.hide();
  for (let i = 0; i < 3; i++) { await bob.screen.getByLabel('Back').tap(); await wait(1); }
  await restoreFrom(bob, 'Bob', words, RELAY, false, true, { open: false });
  await wait(20);
  await openTab(alice, 'Chats');
  await expect(text(alice, '1 contact request')).not.toBeVisible();

  // The same invite is still good, now opened as a link before another restore.
  emptyPhone(bob);
  await bob.openUrl(link);
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await restoreFrom(bob, 'Bob', words, RELAY, false, true, { open: false, until: /^Send (private )?request$/ });
  await expect(text(alice, '1 contact request')).not.toBeVisible();
  await text(bob, /^Send (private )?request$/).tap();
  await text(alice, '1 contact request').tap({ timeout: 60_000 });
  await expect(text(alice, 'Never sent')).not.toBeVisible();
  await text(alice, 'Accept').tap();
  await expect(text(alice, 'Only people in this chat can read messages')).toBeVisible();
  await send(alice, 'After the restore');
  await openTab(bob, 'Chats');
  await expect(text(bob, /After the restore/).first()).toBeVisible({ timeout: 60_000 });
});
