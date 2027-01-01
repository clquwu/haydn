import { expect, test } from './support/phones';
import { createAccount, fill, inviteLink, openChat, openTab, send, startOver, text } from './support/haydn';
import { backUp, emptyPhone, readWords, restoreFrom } from './support/restore';

/*
 * After a restore, a chat and groups go on without a tap on the other phone. Empties both phones.
 * With `records-soon`, everything that waits for a random time is due at once.
 */
const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const MINUTE = 60_000;
const tag = Date.now().toString(36).slice(-4);

test('a chat and the groups of both go on after a restore', async ({ phones: { alice, bob } }) => {
  test.setTimeout(20 * MINUTE);
  await startOver(alice, bob);
  await createAccount(alice, 'Alice');
  await createAccount(bob, 'Bob');
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await expect(text(alice, 'Copy link')).toBeVisible();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^Send (private )?request$/)).toBeVisible();
  await bob.screen.keyboard.hide();
  await text(bob, /^Send (private )?request$/).tap();
  await text(alice, 'Requests (1)').tap({ timeout: 45_000 });
  await text(alice, 'Accept').tap();
  await expect(text(alice, 'Only people in this chat can read messages')).toBeVisible({ timeout: MINUTE });
  await send(alice, `Hello ${tag}`);
  await openChat(bob, 'Alice');
  await expect(text(bob, `Hello ${tag}`)).toBeVisible();
  await send(bob, `Hi ${tag}`);
  await expect(text(alice, `Hi ${tag}`)).toBeVisible();

  for (const [maker, other, name] of [[alice, 'Bob', `By Alice ${tag}`], [bob, 'Alice', `By Bob ${tag}`]] as const) {
    await openTab(maker, 'Chats');
    await maker.screen.getByLabel('New chat').tap();
    await text(maker, 'New group').first().tap();
    await fill(maker.screen.getByRole('textfield').first(), name);
    await maker.screen.keyboard.hide();
    await text(maker, other).last().tap();
    await text(maker, 'Create group').last().tap();
    const guest = maker === alice ? bob : alice;
    await openTab(guest, 'Chats');
    // The key only goes out once the maker's phone has checked the new contact, with its next full sync.
    await expect(text(guest, name).first()).toBeVisible({ timeout: 3 * MINUTE });
    await openChat(guest, name);
    await send(maker, `Before in ${name}`);
    await expect(text(guest, `Before in ${name}`)).toBeVisible();
  }
  await backUp(bob);
  const words = await readWords(bob);
  await new Promise((done) => setTimeout(done, 20_000));

  emptyPhone(bob);
  await restoreFrom(bob, 'Bob', words, RELAY);
  await openTab(bob, 'Chats');
  await text(bob, 'Alice').first().tap();
  await expect(text(bob, `Hi ${tag}`)).toBeVisible({ timeout: MINUTE });
  const began = Date.now();
  // It waits, and nobody taps anything on Alice's phone.
  await send(bob, `From the new phone ${tag}`);
  await openTab(alice, 'Chats');
  await text(alice, 'Bob').first().tap();
  await expect(text(alice, `From the new phone ${tag}`)).toBeVisible({ timeout: 5 * MINUTE });
  console.log(`GOES ON: the first message was there ${Date.now() - began} ms after it was written`);
  await expect(text(alice, 'Bob set up Haydn on a new phone.')).toBeVisible();
  await expect(text(alice, `Hi ${tag}`)).toBeVisible();
  await expect(text(bob, 'You set up Haydn on a new phone.')).toBeVisible();
  await send(alice, `Welcome ${tag}`);
  await expect(text(bob, `Welcome ${tag}`)).toBeVisible({ timeout: MINUTE });
  await expect(text(bob, 'Waiting')).not.toBeVisible();

  // One chat with each other, not two.
  for (const [phone, other] of [[alice, 'Bob'], [bob, 'Alice']] as const) {
    await openTab(phone, 'Chats');
    await expect(phone.screen.getByText(other, { exact: true })).toHaveCount(1);
  }

  for (const name of [`By Alice ${tag}`, `By Bob ${tag}`]) {
    await openChat(bob, name);
    await openChat(alice, name);
    await expect(text(bob, `Before in ${name}`)).toBeVisible();
    await expect(text(alice, `Before in ${name}`)).toBeVisible();
    // The composer comes back once the group goes on there.
    await expect(text(bob, /set up Haydn on a new phone|^You’re in this group again/).first()).toBeVisible({ timeout: 5 * MINUTE });
    await send(bob, `Bob again in ${name}`);
    await expect(text(alice, `Bob again in ${name}`)).toBeVisible({ timeout: 3 * MINUTE });
    await send(alice, `Alice again in ${name}`);
    await expect(text(bob, `Alice again in ${name}`)).toBeVisible({ timeout: MINUTE });
  }
});
