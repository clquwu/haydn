import { expect, test, type Phone } from './support/phones';
import { createAccount, fill, openChat, openTab, inviteLink, send, startOver, text } from './support/haydn';
import { address, localServers } from './support/local-servers';

test.describe.configure({ mode: 'serial' });

// Two servers of its own, so a phone can be cut off from one of them.
const TARGET = 8797;
const FORWARDER = 8798;
const { start, stop, allow, cutOff, ask, stopAll } = localServers('forwarding');

async function useForwarder(phone: Phone) {
  await openTab(phone, 'You');
  await text(phone, /^Network privacy/).scrollIntoViewIfNeeded();
  await text(phone, /^Network privacy/).tap();
  await expect(text(phone, '2-hop OHTTP gateway URL')).toHaveCount(1);
  await fill(phone.screen.getByRole('textfield').nth(1), address(FORWARDER));
  await phone.screen.keyboard.hide();
  await text(phone, 'Save network settings').scrollIntoViewIfNeeded();
  await text(phone, 'Save network settings').tap();
  await expect(text(phone, 'Save network settings')).toHaveCount(0);
  await openTab(phone, 'Chats');
}

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(async ({ phones: { alice, bob } }) => {
  await start(TARGET, FORWARDER);
  await start(FORWARDER, TARGET);
  for (const phone of [alice, bob]) for (const port of [TARGET, FORWARDER]) allow(phone, port);
});

test.afterAll(async ({ phones: { alice, bob } }) => {
  // Only these two: the test tool may use others.
  for (const phone of [alice, bob]) for (const port of [TARGET, FORWARDER]) cutOff(phone, port);
  await stopAll();
});

test('everything works on phones that can only reach the forwarding server', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await createAccount(alice, 'Alice', undefined, address(TARGET));
  await createAccount(bob, 'Bob', undefined, address(TARGET));
  for (const phone of [alice, bob]) {
    await useForwarder(phone);
    cutOff(phone, TARGET);
  }
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await expect(text(alice, 'Copy link')).toBeVisible();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^Send (private )?request$/)).toBeVisible();
  await bob.screen.keyboard.hide();
  await text(bob, /^Send (private )?request$/).tap();
  await text(alice, 'Requests (1)').tap({ timeout: 45_000 });
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await send(bob, 'Through another server');
  await expect(text(alice, 'Through another server')).toHaveCount(1, { timeout: 60_000 });
  await send(alice, 'And back');
  await expect(text(bob, 'And back')).toHaveCount(1);
});

test('nothing goes around a forwarding server that is down', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  for (const phone of [alice, bob]) allow(phone, TARGET);
  await stop(FORWARDER);
  // Counted at the server too: Bob couldn't see a message that went around the forwarding server.
  const received = () => ask(TARGET, 'SELECT count(*) FROM replica_objects', 'coppice_replica.sqlite');
  const before = received();
  await send(alice, 'Waits for the server');
  await new Promise((done) => setTimeout(done, 15_000));
  expect(received()).toBe(before);
  await expect(text(bob, 'Waits for the server')).toHaveCount(0);
  await start(FORWARDER, TARGET);
  await expect(text(bob, 'Waits for the server')).toHaveCount(1, { timeout: 60_000 });
  expect(Number(received())).toBeGreaterThan(Number(before));
});

test('a server that comes back with a different key gets nothing', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  const sql = (command: string) => ask(TARGET, command);
  await stop(TARGET);
  const key = sql('SELECT hex(private_key) FROM node_identity');
  sql(`UPDATE node_identity SET private_key = x'${'42'.repeat(32)}'`);
  await start(TARGET, FORWARDER);
  await send(alice, 'Not for an impostor');
  await new Promise((done) => setTimeout(done, 15_000));
  await expect(text(bob, 'Not for an impostor')).toHaveCount(0);
  await stop(TARGET);
  sql(`UPDATE node_identity SET private_key = x'${key}'`);
  await start(TARGET, FORWARDER);
  await expect(text(bob, 'Not for an impostor')).toHaveCount(1, { timeout: 90_000 });
});
