import { randomBytes } from 'node:crypto';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { talks } from './support/calls';
import { APP, expect, test, type Phone } from './support/phones';
import { addressServer } from './support/address-server';
import { adb, fill, openActions, openChat, openFiles, openTab, pushFile, servers, settingsRow, tapAction, text } from './support/haydn';
import { goesOverNodes, open, writeNodes } from './support/quilibrium';

// Needs the chat from 1-chat.test.ts and private Quilibrium nodes on this computer, see 5-quilibrium.test.ts. The server
// that tells phones their address also only runs here, instead of a public one. HAYDN_ADDRESS_SERVER=host:port asks a real
// one, whose questions can't be counted here.
const nodes = (process.env.HAYDN_QUIL_NODES ?? '').split(',').filter(Boolean);
const PORT = 3490;
const real = process.env.HAYDN_ADDRESS_SERVER;
const tag = Date.now().toString(36).slice(-4);
const group = `Hikers ${tag}`;
const callLog = (phone: Phone) => adb(phone, 'logcat', '-d', '-s', 'HaydnCalls:*').toString();

test.skip(!nodes.length || nodes.some((node) => !node.startsWith('10.0.2.2:')), 'no private nodes');

let address: Awaited<ReturnType<typeof addressServer>>;

test.beforeAll(async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  servers('servers');
  address = await addressServer(PORT);
  for (const phone of [alice, bob]) {
    writeNodes(phone, nodes.map((node, i) => `${node} ${['Haydn', 'Anna', 'Ben'][i] ?? 'Cleo'}`));
    adb(phone, 'shell', `run-as ${APP} sh -c 'echo ${real ?? `10.0.2.2:${PORT}`} > files/address-servers'`);
    adb(phone, 'shell', `am force-stop ${APP}`);
    open(phone);
  }
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), group);
  await alice.screen.keyboard.hide();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Create group').last().tap();
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 60_000 });
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await goesOverNodes(alice, bob, tag, 120_000);
  // Without needing it, nobody asks.
  await alice.screen.getByLabel('Audio call').tap();
  await expect(text(bob, 'Incoming call')).toBeVisible({ timeout: 30_000 });
  await bob.screen.getByLabel('Decline call').tap();
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 30_000 });
  expect(address.asked()).toBe(0);
  for (const server of ['relay', 'relay2', 'turn']) servers('stop', server);
});

test.afterAll(async ({ phones: { alice, bob } }) => {
  servers('servers');
  await address.stop();
  for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} rm files/address-servers`);
});

for (const [from, to, bytes] of [['alice', 'bob', 2_000_000], ['bob', 'alice', 20_000]] as const) {
  test(`${bytes} bytes go from ${from} to ${to} while no server of Haydn answers`, async ({ phones }) => {
    test.setTimeout(240_000);
    const [sender, receiver] = [phones[from], phones[to]];
    for (const phone of [sender, receiver]) adb(phone, 'logcat', '-c');
    const name = `no-server-${from}-${tag}.bin`;
    const file = join(mkdtempSync(join(tmpdir(), 'haydn-')), name);
    writeFileSync(file, randomBytes(bytes));
    pushFile(sender, file, `/sdcard/Download/${name}`);
    await sender.screen.getByLabel('Attach photo or file').tap();
    await openFiles(sender);
    await text(sender, name).first().tap();
    const began = Date.now();
    await text(sender, 'Send').tap();
    await expect(text(receiver, name).last()).toBeVisible({ timeout: 90_000 });
    console.log(`${bytes} bytes after ${Date.now() - began} ms`);
    const log = (phone: Phone) => adb(phone, 'logcat', '-d', '-s', 'HaydnDirect:*').toString();
    expect(log(sender)).toMatch(/sent \d+ bytes/);
    expect(log(receiver)).toMatch(/received \d+ bytes/);
  });
}

test('a file that is forwarded to two chats reaches one, and Alice reads which one did not get it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  // Bob sent it before. A group needs a server for files, this chat doesn't.
  const name = `no-server-bob-${tag}.bin`;
  await openActions(alice, name);
  await tapAction(alice, 'Forward message');
  await expect(text(alice, 'Forward to')).toBeVisible();
  await text(alice, 'Bob').last().tap();
  await text(alice, group).last().tap();
  await expect(text(alice, /^2 of 5 selected$/)).toBeVisible();
  await text(alice, 'Forward').last().tap();
  const problem = text(alice, new RegExp(`^${group}: Couldn.t send your file`));
  await expect(problem).toBeVisible({ timeout: 120_000 });
  await expect.poll(() => text(bob, name).count(), { timeout: 60_000 }).toBe(2);
});

test('on mobile data, a file of 3 MB comes after a tap, straight from the other phone', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  const network = adb(bob, 'shell', 'dumpsys wifi').match(/SSID: "([^"]+)"/)?.[1] ?? 'AndroidWifi';
  const metered = (on: boolean) => {
    // It answers with an error although it works.
    adb(bob, 'shell', `cmd netpolicy set metered-network ${network} ${on} || true`);
    expect(adb(bob, 'shell', 'cmd netpolicy list wifi-networks')).toContain(`${network};${on}`);
  };
  metered(true);
  try {
    for (const phone of [alice, bob]) adb(phone, 'logcat', '-c');
    const name = `no-server-tap-${tag}.bin`;
    const file = join(mkdtempSync(join(tmpdir(), 'haydn-')), name);
    writeFileSync(file, randomBytes(3_000_000));
    pushFile(alice, file, `/sdcard/Download/${name}`);
    await alice.screen.getByLabel('Attach photo or file').tap();
    await openFiles(alice);
    await text(alice, name).first().tap();
    await text(alice, 'Send').tap();
    await expect(text(bob, name).last()).toBeVisible({ timeout: 90_000 });
    await bob.screen.getByLabel('Get this file').last().tap({ timeout: 60_000 });
    await expect(text(bob, /Tap to get it|Getting it|both online/)).toHaveCount(0, { timeout: 90_000 });
    console.log(adb(bob, 'logcat', '-d', '-s', 'HaydnDirect:*', 'HaydnLarge:*').toString().split('\n').slice(-6).join('\n'));
  } finally {
    metered(false);
  }
});

for (const [from, to, kind] of [['alice', 'bob', 'Audio'], ['bob', 'alice', 'Video']] as const) {
  test(`${from} calls ${to} with ${kind.toLowerCase()} while no server of Haydn answers`, async ({ phones }) => {
    test.setTimeout(240_000);
    const [caller, called] = [phones[from], phones[to]];
    const before = address.asked();
    await caller.screen.getByLabel(`${kind} call`).tap();
    await expect(text(called, 'Incoming call')).toBeVisible({ timeout: 45_000 });
    await called.screen.getByLabel(`Answer with ${kind.toLowerCase()}`).tap();
    // The timer only starts once media can flow between the phones.
    for (const phone of [caller, called]) await talks(phone, 45_000);
    if (!real) expect(address.asked()).toBeGreaterThan(before);
    for (const phone of [caller, called]) expect(callLog(phone)).toContain('finds its address: public');
    await caller.screen.getByLabel('End call').tap();
    for (const phone of [caller, called]) await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 45_000 });
  });
}

test('a call rings in the list of chats, and declining it ends it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await openTab(bob, 'Chats');
  await alice.screen.getByLabel('Audio call').tap();
  await expect(text(bob, 'Incoming call')).toBeVisible({ timeout: 50_000 });
  await bob.screen.getByLabel('Decline call').tap();
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 45_000 });
  await openChat(bob, 'Alice');
});

test('who hides their IP address asks nobody for it, and the call ends by itself', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const title = 'Hide my IP address from contacts';
  const flip = async () => {
    await (await settingsRow(alice, title)).tap();
    await openTab(alice, 'Chats');
    await openChat(alice, 'Bob');
  };
  await flip();
  try {
    const before = address.asked();
    adb(alice, 'logcat', '-c');
    await alice.screen.getByLabel('Audio call').tap();
    // It may ring until this phone knows that no server for calls answers.
    await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 45_000 });
    await expect(text(bob, 'Incoming call')).not.toBeVisible({ timeout: 45_000 });
    expect(address.asked()).toBe(before);
    expect(callLog(alice)).not.toContain('finds its address');
  } finally {
    await flip();
  }
});
