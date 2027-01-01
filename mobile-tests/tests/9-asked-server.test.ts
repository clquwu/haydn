import { APP, expect, test } from './support/phones';
import { createAccount, inviteLink, openTab, send, startOver, text } from './support/haydn';
import { address, localServers } from './support/local-servers';

test.describe.configure({ mode: 'serial' });

// Alice uses both servers, Bob only one. Alice's app wants the chat on both, but only Bob decides whom his phone contacts.
const ONE = 8797;
const TWO = 8798;
const { start, stop, allow, ask, stopAll } = localServers('asked');
/** New chats are spread over Alice's servers. Bob uses the one that her invite names. */
let [shared, hers] = [ONE, TWO];
const accounts = (port: number) => ask(port, 'SELECT DISTINCT account_id FROM account_statements').split('\n').filter(Boolean);
let alices = new Set<string>();
const bobsOnHers = () => {
  const there = new Set(accounts(hers));
  return accounts(shared).filter((id) => there.has(id) && !alices.has(id)).length;
};

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(async ({ phones: { alice, bob } }) => {
  await start(ONE, TWO);
  await start(TWO, ONE);
  for (const phone of [alice, bob]) for (const port of [ONE, TWO]) allow(phone, port);
});
test.afterAll(stopAll);

test('a phone asks before it uses a server that somebody else chose', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await createAccount(alice, 'Alice', undefined, `${address(ONE)}, ${address(TWO)}`);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  const link = await inviteLink(alice);
  if (new URL(link).searchParams.get('r')!.endsWith(`:${TWO}`)) [shared, hers] = [TWO, ONE];
  alices = new Set([...accounts(ONE), ...accounts(TWO)]);
  await bob.openUrl(link);
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, address(shared));
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await openTab(bob, 'Chats');
  await text(bob, 'Alice').first().tap();
  await expect(text(bob, 'Use another server?')).toBeVisible({ timeout: 90_000 });
  await expect(text(bob, address(hers))).toBeVisible();
  expect(bobsOnHers()).toBe(0);
  await text(bob, 'Not now').tap();
  await send(bob, 'Only this one for me');
  await expect(text(alice, 'Only this one for me')).toBeVisible();
  await send(alice, 'Fine');
  await expect(text(bob, 'Fine')).toBeVisible();
  expect(bobsOnHers()).toBe(0);
});

test('after agreeing, the chat goes on without the first server', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  await bob.terminateApp(APP);
  await bob.launchApp(APP);
  // The question covers the chat, so openChat would wait for the message box.
  await text(bob, 'Alice').first().tap();
  await text(bob, 'Use it').tap();
  await expect.poll(bobsOnHers, { timeout: 60_000 }).toBe(1);
  await stop(shared);
  await send(alice, 'The first is gone');
  await expect(text(bob, 'The first is gone')).toBeVisible({ timeout: 60_000 });
  await send(bob, 'I still get this');
  await expect(text(alice, 'I still get this')).toBeVisible({ timeout: 60_000 });
});
