import { APP, expect, test } from './support/phones';
import { createAccount, openChat, scanQr, send, servers, text } from './support/haydn';
import { address, localServers } from './support/local-servers';

test.describe.configure({ mode: 'serial' });

// Alice uses both servers, Bob only the first. Alice's app wants the chat on both, but only Bob decides whom his phone contacts.
const ONE = 8797;
const TWO = 8798;
const { start, stop, allow, cutOff, ask, stopAll } = localServers('asked');
const bobIsOn = (port: number) => ask(port, 'SELECT COUNT(DISTINCT account_id) FROM account_statements');

test.beforeAll(() => servers('apps'));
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
  await bob.openUrl(await scanQr(alice));
  await expect(text(bob, 'Continue & send hello')).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, address(ONE));
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await expect(text(bob, 'Use another server?')).toBeVisible({ timeout: 90_000 });
  await expect(text(bob, address(TWO))).toBeVisible();
  expect(String(bobIsOn(TWO))).toBe('1');
  await text(bob, 'Not now').tap();
  await send(bob, 'Only the first for me');
  await expect(text(alice, 'Only the first for me')).toBeVisible();
  await send(alice, 'Fine');
  await expect(text(bob, 'Fine')).toBeVisible();
  expect(String(bobIsOn(TWO))).toBe('1');
});

test('after agreeing, the chat goes on without the first server', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  await bob.terminateApp(APP);
  await bob.launchApp(APP);
  // The question covers the chat, so openChat would wait for the message box.
  await text(bob, 'Alice').first().tap();
  await text(bob, 'Use it').tap();
  await expect.poll(() => String(bobIsOn(TWO)), { timeout: 60_000 }).toBe('2');
  await stop(ONE);
  await send(alice, 'The first is gone');
  await expect(text(bob, 'The first is gone')).toBeVisible({ timeout: 60_000 });
  await send(bob, 'I still get this');
  await expect(text(alice, 'I still get this')).toBeVisible({ timeout: 60_000 });
});
