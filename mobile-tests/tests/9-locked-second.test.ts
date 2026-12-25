import { APP, expect, test } from './support/phones';
import { adb, createAccount, inviteLink, lock, notifications, openChat, openTab, send, startOver, text, unlock } from './support/haydn';
import { address, localServers } from './support/local-servers';

// Starts over with two new accounts that both use two servers of this test's own.
const ONE = 8797;
const TWO = 8798;
const { start, stop, allow, ask, stopAll } = localServers('locked');

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(async ({ phones: { alice, bob } }) => {
  await start(ONE, TWO);
  await start(TWO, ONE);
  for (const phone of [alice, bob]) for (const port of [ONE, TWO]) allow(phone, port);
});
test.afterAll(stopAll);

test('a locked phone hears about a message while one of the two servers is down', async ({ phones: { alice, bob } }) => {
  test.setTimeout(400_000);
  const both = `${address(ONE)}, ${address(TWO)}`;
  await createAccount(alice, 'Alice', undefined, both);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, both);
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await send(bob, 'Both are up');
  await expect(text(alice, 'Both are up')).toBeVisible();
  await expect.poll(() => [ONE, TWO].map((port) => ask(port, 'SELECT COUNT(*) FROM mirrors')).join(' '), { timeout: 60_000 }).toBe('1 1');
  await new Promise((done) => setTimeout(done, 3_000));
  await send(alice, 'Now on two');
  await expect(text(bob, 'Now on two')).toBeVisible();
  await openTab(bob, 'Chats');

  // Whichever of them the chat started on: each is down once.
  for (const [port, other] of [[ONE, TWO], [TWO, ONE]]) {
    lock(bob);
    try {
      await stop(port);
      await new Promise((done) => setTimeout(done, 5_000));
      await send(alice, `While ${port} is down`);
      await expect.poll(() => notifications(bob), { timeout: 60_000 }).toContain('You may have new messages');
    } finally {
      await unlock(bob);
    }
    adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
    await openChat(bob, 'Alice');
    await expect(text(bob, `While ${port} is down`)).toHaveCount(1, { timeout: 45_000 });
    await expect.poll(() => notifications(bob), { timeout: 15_000 }).not.toContain('You may have new messages');
    await openTab(bob, 'Chats');
    await start(port, other);
    await new Promise((done) => setTimeout(done, 10_000));
  }
});
