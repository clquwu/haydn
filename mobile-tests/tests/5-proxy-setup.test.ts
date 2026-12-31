import { connect, createServer, type Server, type Socket } from 'node:net';
import { APP, expect, test, type Phone } from './support/phones';
import { field, fill, openTab, RELAY, setupStep, skipLockStep, startOver, text } from './support/haydn';
import { emptyPhone, readWords } from './support/restore';
import { TestProxy } from './support/proxy';

// Empties both phones. Sets a SOCKS5 proxy before account creation and restore, and verifies nothing goes around it.
const PORT = 8795;
const PROXY = `10.0.2.2:${PORT}`;
const RELAY_PORT = Number(new URL(RELAY).port || 80);
const proxy = new TestProxy(PORT);

let forwarder: Server;
let forwardPort = 0;
let forwarded = 0;
const forwardSockets = new Set<Socket>();

// Note: signed requests would fail behind the forwarder (origin port mismatch -> 401); setup and restore here use unsigned requests only.
function startForwarder(): Promise<void> {
  forwarder = createServer((client) => {
    forwarded++;
    const drop = () => client.destroy();
    forwardSockets.add(client.on('error', drop).on('close', () => forwardSockets.delete(client)));
    const upstream = connect(RELAY_PORT, '127.0.0.1').on('error', drop).on('close', drop);
    client.on('close', () => upstream.destroy());
    client.pipe(upstream).pipe(client);
  });
  return new Promise<void>((done) => {
    forwarder.listen(0, '127.0.0.1', () => {
      forwardPort = (forwarder.address() as { port: number }).port;
      done();
    });
  });
}

function stopForwarder() {
  forwarder?.close();
  for (const socket of forwardSockets) socket.destroy();
}

const relayViaForwarder = () => `http://10.0.2.2:${forwardPort}`;

test.describe.configure({ mode: 'serial' });
test.beforeAll(async ({ phones: { alice, bob } }) => {
  await startForwarder();
  await proxy.listen();
  await startOver(alice, bob);
});
test.afterAll(() => {
  proxy.stop();
  stopForwarder();
});

async function setNetwork(phone: Phone, relays: string, socks: string) {
  const open = text(phone, 'Server addresses (comma-separated)');
  await expect.poll(async () => {
    if (!(await open.isVisible())) await phone.screen.getByLabel('Network settings').tap({ timeout: 2_000 }).catch(() => {});
    await new Promise((next) => setTimeout(next, 700));
    return open.isVisible();
  }, { timeout: 30_000 }).toBe(true);
  await fill(phone.screen.getByRole('textfield').first(), relays);
  await fill(phone.screen.getByRole('textfield').last(), socks);
  await phone.screen.keyboard.hide();
  await expect.poll(async () => {
    await text(phone, 'Done').tap({ timeout: 2_000 }).catch(() => {});
    await new Promise((next) => setTimeout(next, 700));
    return open.isVisible();
  }, { timeout: 30_000 }).toBe(false);
}

async function expectSavedProxy(phone: Phone, value: string) {
  await openTab(phone, 'You');
  await text(phone, /^Network/).first().scrollIntoViewIfNeeded();
  await text(phone, /^Network/).first().tap();
  await expect.poll(async () => (await phone.screen.getByRole('textfield').first().getText()).trim()).toBe(value);
  await phone.screen.getByLabel('Close sheet').first().tap();
}

test('setup sends requests through the proxy and keeps it afterwards', async ({ phones: { alice } }) => {
  test.setTimeout(240_000);
  proxy.reset();
  forwarded = 0;
  await setNetwork(alice, relayViaForwarder(), PROXY);
  await setupStep(alice, 'Create account', 'What’s your name?');
  await fill(field(alice, 0), 'Alice');
  await setupStep(alice, 'Continue', 'Choose a username');
  await setupStep(alice, 'Skip', 'Got an invite?');
  await text(alice, 'Finish').tap();
  await skipLockStep(alice);
  expect(forwarded).toBeGreaterThan(0);
  await expect.poll(() => forwarded === proxy.ports.filter((port) => port === forwardPort).length, { timeout: 10_000 }).toBe(true);
  await expectSavedProxy(alice, PROXY);
});

test('restore sends requests through the proxy, keeps it, and stops when the proxy is off', async ({ phones: { alice } }) => {
  test.setTimeout(400_000);
  const words = await readWords(alice);
  emptyPhone(alice);
  await alice.launchApp(APP);

  // With the proxy off, nothing reaches the forwarder during restore.
  proxy.stop();
  proxy.reset();
  forwarded = 0;
  await setNetwork(alice, relayViaForwarder(), PROXY);
  await setupStep(alice, 'I already have an account', 'Welcome back');
  await fill(alice.screen.getByRole('textfield').last(), words);
  await setupStep(alice, 'Continue', 'Almost there');
  await fill(field(alice, 0), 'Alice');
  await alice.screen.keyboard.hide();
  await text(alice, 'Restore Haydn account').scrollIntoViewIfNeeded();
  await text(alice, 'Restore Haydn account').tap();
  await new Promise((done) => setTimeout(done, 15_000));
  await expect(alice.screen.getByLabel('New chat')).not.toBeVisible();
  expect(proxy.opened).toBe(0);
  expect(forwarded).toBe(0);

  // Once the proxy is back, restore succeeds through it and Settings still shows it.
  await proxy.listen();
  await text(alice, 'Restore Haydn account').scrollIntoViewIfNeeded();
  await text(alice, 'Restore Haydn account').tap();
  await skipLockStep(alice, alice.screen.getByLabel('New chat'), 60_000);
  expect(forwarded).toBeGreaterThan(0);
  await expect.poll(() => forwarded === proxy.ports.filter((port) => port === forwardPort).length, { timeout: 10_000 }).toBe(true);
  await expectSavedProxy(alice, PROXY);
});
