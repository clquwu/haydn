import { expect, test } from './support/phones';
import { createAccount, openChat, openTab, scanQr, send, servers, text } from './support/haydn';

// Starts over with two new accounts that both use two relays. Runs last.
// Real relays also hide IP addresses by passing requests on to each other. That needs HTTPS, so it is not covered here.
const relays = 'http://10.0.2.2:8787, http://10.0.2.2:8791';

test.describe.configure({ mode: 'serial' });
test.beforeAll(() => servers('apps'));
test.afterAll(() => { for (const name of ['relay', 'relay2']) servers('resume', name); });

test('two people with two relays can chat', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await createAccount(alice, 'Alice', undefined, relays);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await scanQr(alice));
  await expect(text(bob, 'Continue & send hello')).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, relays);
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await text(bob, 'Alice').tap();
  await send(bob, 'Both are up');
  await expect(text(alice, 'Both are up')).toBeVisible();
});

test('a chat does not notice the other relay stopping', async ({ phones: { alice, bob } }) => {
  servers('pause', 'relay2');
  await send(alice, 'The second is down');
  await expect(text(bob, 'The second is down')).toBeVisible({ timeout: 20_000 });
  await send(bob, 'I see');
  await expect(text(alice, 'I see')).toBeVisible({ timeout: 20_000 });
  servers('resume', 'relay2');
});

test('a chat waits for its own relay, and new chats use the other', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await openChat(alice, 'Bob');
  servers('pause', 'relay');
  // Haydn never moves a chat to another relay by itself.
  await send(alice, 'Sent while its relay was down');
  await expect(text(alice, /Waiting for connection/)).toBeVisible({ timeout: 30_000 });
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await expect(text(alice, 'Copy link')).toBeVisible({ timeout: 40_000 });
  await alice.screen.pressButton('BACK');

  servers('resume', 'relay');
  await expect(text(bob, 'Sent while its relay was down')).toBeVisible({ timeout: 60_000 });
  await expect(text(bob, 'Sent while its relay was down')).toHaveCount(1);
});
