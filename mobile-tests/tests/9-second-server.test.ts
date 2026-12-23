import { expect, test } from './support/phones';
import { createAccount, openChat, openTab, inviteLink, send, startOver, text } from './support/haydn';
import { address, localServers } from './support/local-servers';

test.describe.configure({ mode: 'serial' });

// Both phones use both servers. The invite's server becomes the chat's first one, and the app adds the other.
const ONE = 8797;
const TWO = 8798;
const { start, stop, allow, cutOff, ask, stopAll } = localServers('second');
const kept = () => [ONE, TWO].map((port) => ask(port, 'SELECT COUNT(*) FROM mirrors')).join(' ');

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(async ({ phones: { alice, bob } }) => {
  await start(ONE, TWO);
  await start(TWO, ONE);
  for (const phone of [alice, bob]) for (const port of [ONE, TWO]) allow(phone, port);
});
test.afterAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) for (const port of [ONE, TWO]) cutOff(phone, port);
  await stopAll();
});

test('a new chat is soon on both servers', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const both = `${address(ONE)}, ${address(TWO)}`;
  await createAccount(alice, 'Alice', undefined, both);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, 'Continue & send hello')).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, both);
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await send(bob, 'Both are up');
  await expect(text(alice, 'Both are up')).toBeVisible();
  await expect.poll(kept, { timeout: 60_000 }).toBe('1 1');
  // Bob hears about the second server inside the chat. Whatever comes after that shows that he knows.
  await new Promise((done) => setTimeout(done, 3_000));
  await send(alice, 'Now on two');
  await expect(text(bob, 'Now on two')).toBeVisible();
});

for (const [name, port, other] of [['first', ONE, TWO], ['second', TWO, ONE]] as const) {
  test(`the chat goes on while the ${name} server is down`, async ({ phones: { alice, bob } }) => {
    test.setTimeout(200_000);
    await stop(port);
    await send(alice, `Without the ${name}`);
    await expect(text(bob, `Without the ${name}`)).toBeVisible({ timeout: 45_000 });
    await send(bob, `Me too, no ${name}`);
    await expect(text(alice, `Me too, no ${name}`)).toBeVisible({ timeout: 45_000 });
    await start(port, other);
    await send(alice, `The ${name} is back`);
    await expect(text(bob, `The ${name} is back`)).toBeVisible({ timeout: 45_000 });
    // Time for the servers to compare, and for the phones to look at both.
    await new Promise((done) => setTimeout(done, 20_000));
    for (const message of [`Without the ${name}`, `Me too, no ${name}`, `The ${name} is back`]) {
      for (const phone of [alice, bob]) await expect(text(phone, message)).toHaveCount(1);
    }
  });
}

test('the second server can be turned off and on again', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await openTab(alice, 'You');
  const choice = text(alice, 'Keep each chat on two servers');
  await choice.scrollIntoViewIfNeeded();
  await choice.tap();
  await expect.poll(kept, { timeout: 60_000 }).toBe('0 0');
  await choice.tap();
  await expect.poll(kept, { timeout: 60_000 }).toBe('1 1');
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await send(alice, 'Still here');
  await expect(text(bob, 'Still here')).toBeVisible();
});
