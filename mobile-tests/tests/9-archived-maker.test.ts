import { expect, test } from './support/phones';
import { fill, openTab, send, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';

// Needs the chat from 1-chat.test.ts, and replaces Bob's phone. So it belongs at the end.
const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const tag = Date.now().toString(36).slice(-4);
const group = `Archived ${tag}`;

test('a group can only be read once its maker has a new phone, if the chat with them is in the archive', async ({ phones: { alice, bob } }) => {
  test.setTimeout(25 * 60_000);
  await openTab(bob, 'Chats');
  await bob.screen.getByLabel('New chat').tap();
  await text(bob, 'New group').first().tap();
  await fill(bob.screen.getByRole('textfield').first(), group);
  await bob.screen.keyboard.hide();
  await text(bob, 'Alice').last().tap();
  await text(bob, 'Create group').last().tap();
  await openTab(alice, 'Chats');
  await text(alice, group).first().tap();
  await send(bob, `From the maker ${tag}`);
  await expect(text(alice, `From the maker ${tag}`)).toBeVisible();

  await openTab(alice, 'Chats');
  await text(alice, 'Bob').first().tap();
  await alice.screen.getByLabel('Chat info').tap();
  await text(alice, 'Archive this chat and stop sending here').scrollIntoViewIfNeeded();
  await text(alice, 'Archive this chat and stop sending here').tap();
  if (await text(alice, /^Archive( chat)?$/).last().isVisible()) await text(alice, /^Archive( chat)?$/).last().tap();

  // Archiving only tidies up: the group goes on in both directions.
  await openTab(alice, 'Chats');
  await text(alice, group).first().tap();
  await send(alice, `Still here ${tag}`);
  await expect(text(bob, `Still here ${tag}`)).toBeVisible();
  await send(bob, `Me too ${tag}`);
  await expect(text(alice, `Me too ${tag}`)).toBeVisible();

  const words = await readWords(bob);
  // The contact list is saved up to 50 s after a change.
  await new Promise((done) => setTimeout(done, 75_000));
  emptyPhone(bob);
  await restoreFrom(bob, 'Bob', words, RELAY);
  const since = Date.now();
  // With only one server there is nobody who could pass questions on. Then the app fetches the list of somebody in the archive
  // every 10 to 15 minutes. With three servers it knows much sooner, see 9-three-servers.test.ts.
  await expect(text(alice, /^The person who made this group has a new phone/)).toBeVisible({ timeout: 17 * 60_000 });
  console.log(`Alice's phone knew ${Math.round((Date.now() - since) / 1000)} s after the new phone was ready.`);
  await expect(text(alice, `Me too ${tag}`)).toBeVisible();
  await expect(alice.screen.getByLabel('Attach photo or file')).not.toBeVisible();
});
