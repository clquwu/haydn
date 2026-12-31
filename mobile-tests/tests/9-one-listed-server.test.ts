import { expect, test } from './support/phones';
import { createAccount, fill, inviteLink, openChat, openTab, startOver, text } from './support/haydn';
import { talk } from './support/quilibrium';

/*
 * Somebody enters only one server, and it is on the signed list. The app then adds a second one from the list by itself. That one
 * has to get the account too, or it refuses the username and everything else. Runs with `set.sh https`. Empties both phones.
 */
test.skip(!process.env.HAYDN_LOCAL_HTTPS, 'needs `set.sh https`');
test.describe.configure({ mode: 'serial' });
test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
const tag = Date.now().toString(36).slice(-5);
const ONE = 'https://10.0.2.2:8791';
const BOTH = [8787, 8791];

test('the server that the app adds takes the username as well', async ({ phones: { bob } }) => {
  test.setTimeout(240_000);
  const name = `one_${tag}`;
  await createAccount(bob, 'Bob', undefined, ONE);
  await openTab(bob, 'You');
  await text(bob, 'Username').first().tap();
  await fill(bob.screen.getByRole('textfield').last(), name);
  await bob.screen.keyboard.hide();
  await text(bob, /^Publish/).last().tap();
  const began = Date.now();
  await expect(text(bob, `Active: @${name}`).first()).toBeVisible({ timeout: 60_000 });
  console.log(`active after ${Date.now() - began} ms`);
  for (const port of BOTH) await expect.poll(async () => (await fetch(`https://127.0.0.1:${port}/v1/handles/${name}`)).status, { timeout: 60_000 }).toBe(200);
});

test('a chat with somebody who uses both works', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(bob, 'Chats');
  await bob.screen.getByLabel('New chat').tap();
  await text(bob, 'Create one-time invite').tap();
  await alice.openUrl(await inviteLink(bob));
  await expect(text(alice, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(alice, 'Alice', { hello: `Hi ${tag}` });
  await text(bob, 'Requests (1)').tap({ timeout: 60_000 });
  await text(bob, 'Accept').tap();
  await openChat(alice, 'Bob');
  await talk(alice, bob, `There ${tag}`, 90_000);
  await talk(bob, alice, `And back ${tag}`, 60_000);
});
