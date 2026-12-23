import { APP, expect, test } from './support/phones';
import { createAccount, openChat, inviteLink, send, startOver, text } from './support/haydn';
import { address, localServers } from './support/local-servers';

test.describe.configure({ mode: 'serial' });

// Alice uses both servers, Bob only one. Alice's app wants the chat on both, but only Bob decides whom his phone contacts.
const ONE = 8797;
const TWO = 8798;
const { start, stop, allow, cutOff, ask, stopAll } = localServers('asked');
/** New chats are spread over Alice's servers. Bob uses the one that her invite names. */
let [shared, hers] = [ONE, TWO];
const bobIsOn = (port: number) => ask(port, 'SELECT COUNT(DISTINCT account_id) FROM account_statements');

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

test('a phone asks before it uses a server that somebody else chose', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await createAccount(alice, 'Alice', undefined, `${address(ONE)}, ${address(TWO)}`);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  const link = await inviteLink(alice);
  if (new URL(link).searchParams.get('r')!.endsWith(`:${TWO}`)) [shared, hers] = [TWO, ONE];
  await bob.openUrl(link);
  await expect(text(bob, 'Continue & send hello')).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, address(shared));
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await expect(text(bob, 'Use another server?')).toBeVisible({ timeout: 90_000 });
  await expect(text(bob, address(hers))).toBeVisible();
  expect(String(bobIsOn(hers))).toBe('1');
  await text(bob, 'Not now').tap();
  await send(bob, 'Only this one for me');
  await expect(text(alice, 'Only this one for me')).toBeVisible();
  await send(alice, 'Fine');
  await expect(text(bob, 'Fine')).toBeVisible();
  expect(String(bobIsOn(hers))).toBe('1');
});

test('after agreeing, the chat goes on without the first server', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  await bob.terminateApp(APP);
  await bob.launchApp(APP);
  // The question covers the chat, so openChat would wait for the message box.
  await text(bob, 'Alice').first().tap();
  await text(bob, 'Use it').tap();
  await expect.poll(() => String(bobIsOn(hers)), { timeout: 60_000 }).toBe('2');
  await stop(shared);
  await send(alice, 'The first is gone');
  await expect(text(bob, 'The first is gone')).toBeVisible({ timeout: 60_000 });
  await send(bob, 'I still get this');
  await expect(text(alice, 'I still get this')).toBeVisible({ timeout: 60_000 });
});
