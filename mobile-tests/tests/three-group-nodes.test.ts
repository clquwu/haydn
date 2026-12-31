import { APP, expect, type Phone } from './support/phones';
import { adb, createAccount, fill, inviteLink, lock, notifications, openChat, openTab, send, startOver, text, unlock } from './support/haydn';
import { address, localServers } from './support/local-servers';
import { forgetLog, log, open, wait, writeNodes } from './support/quilibrium';
import { test } from './support/three';

test.describe.configure({ mode: 'serial' });

// A group with a shared key goes on over Quilibrium while none of its servers answers. Empties all three phones and has
// servers of its own. Needs a third phone and private Quilibrium nodes on this computer, see 5-quilibrium.test.ts.
const nodes = (process.env.HAYDN_QUIL_NODES ?? '').split(',').filter(Boolean);
test.skip(!process.env.HAYDN_PHONE_C, 'needs a third phone');
test.skip(!nodes.length || nodes.some((node) => !node.startsWith('10.0.2.2:')), 'no private nodes');

const [ONE, TWO] = [8797, 8798];
const { start, stop, allow, stopAll } = localServers('group-nodes');
const both = `${address(ONE)}, ${address(TWO)}`;
const tag = Date.now().toString(36).slice(-4);
const GROUP = `Trip ${tag}`;
const SLOW = { timeout: 120_000 };
const off = (phone: Phone) => adb(phone, 'shell', `am force-stop ${APP}`);
const sees = (phone: Phone, what: string) => expect(text(phone, what)).toHaveCount(1, SLOW);

async function befriend(alice: Phone, guest: Phone, name: string) {
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await guest.openUrl(await inviteLink(alice));
  await expect(text(guest, /^(Chat with |You’re invited)/)).toBeVisible(SLOW);
  await createAccount(guest, name, { hello: `Hi, it is ${name}` }, both);
  await text(alice, 'Requests (1)').tap(SLOW);
  await text(alice, 'Accept').tap();
  await openChat(guest, 'Alice');
}

test.beforeAll(({ phones: { alice, bob }, carol }) => startOver(alice, bob, carol));
test.beforeAll(async ({ phones: { alice, bob }, carol }) => {
  await start(ONE, TWO);
  await start(TWO, ONE);
  for (const phone of [alice, bob, carol]) for (const port of [ONE, TWO]) allow(phone, port);
});
test.afterAll(stopAll);

test('everybody can write while no server answers', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(900_000);
  await createAccount(alice, 'Alice', undefined, both);
  await befriend(alice, bob, 'Bob');
  await befriend(alice, carol, 'Carol');
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), GROUP);
  await alice.screen.keyboard.hide();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Carol').last().tap();
  await text(alice, 'Create group').last().tap();
  const people = [[alice, 'Alice'], [bob, 'Bob'], [carol, 'Carol']] as const;
  for (const phone of [bob, carol]) { await openTab(phone, 'Chats'); await text(phone, GROUP).first().tap(SLOW); }
  for (const [phone, name] of people) {
    await send(phone, `${name} on servers ${tag}`);
    for (const [other] of people) await sees(other, `${name} on servers ${tag}`);
  }
  for (const [phone] of people) { writeNodes(phone, nodes.map((node, i) => `${node} operator${i}`)); forgetLog(phone); }
  await stop(ONE);
  await stop(TWO);
  for (const [phone, name] of people) {
    const began = Date.now();
    await send(phone, `${name} without servers ${tag}`);
    for (const [other] of people) await sees(other, `${name} without servers ${tag}`);
    console.log(`${name}: everybody had it after ${Date.now() - began} ms`);
  }
  for (const [phone] of people) expect(log(phone)).toMatch(/left \d+ letters of a group on nodes/);
});

test('a call says that it needs a server', async ({ phones: { alice } }) => {
  forgetLog(alice);
  await alice.screen.getByLabel('Audio call').tap();
  // The message goes away by itself, and the test tool doesn't see it.
  await expect.poll(() => log(alice)).toContain('no call in a group without servers');
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
});

test('a locked phone tells of a message on the nodes', async ({ phones: { alice }, carol }) => {
  test.setTimeout(400_000);
  await openTab(carol, 'Chats');
  lock(carol);
  try {
    // It looks once a minute, after the servers were silent for a while.
    await wait(75);
    expect(notifications(carol)).not.toContain('You may have new messages');
    await openChat(alice, GROUP);
    await send(alice, `While Carol is locked ${tag}`);
    await expect.poll(() => notifications(carol), { timeout: 200_000 }).toContain('You may have new messages');
  } finally {
    await unlock(carol);
  }
});

test('whoever is removed meanwhile gets nothing more, and a phone that was off finds the rest', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(600_000);
  off(carol);
  await send(bob, `Bob while Carol is off ${tag}`);
  await sees(alice, `Bob while Carol is off ${tag}`);
  await alice.screen.getByLabel('Chat info').tap();
  await alice.screen.getByLabel('Remove Bob').tap();
  await text(alice, 'Remove').last().tap();
  await expect(alice.screen.getByLabel('Remove Bob')).not.toBeVisible();
  await alice.screen.getByLabel('Close chat info').tap();
  await send(alice, `Without Bob ${tag}`);
  await expect(text(bob, 'You are no longer in this group.').first()).toBeVisible(SLOW);
  open(carol);
  await openChat(carol, GROUP);
  for (const what of [`While Carol is locked ${tag}`, `Bob while Carol is off ${tag}`, 'Bob is no longer in this group.', `Without Bob ${tag}`]) await sees(carol, what);
  await send(carol, `Carol knows the new key ${tag}`);
  await sees(alice, `Carol knows the new key ${tag}`);
  await expect(text(bob, `Without Bob ${tag}`)).toHaveCount(0);
  await expect(text(bob, `Carol knows the new key ${tag}`)).toHaveCount(0);
});

test('with the servers back, a phone that was off gets all of it from them, and nothing counts as lost', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(600_000);
  off(carol);
  forgetLog(alice);
  await send(alice, `Carol misses this ${tag}`);
  await expect.poll(() => log(alice)).toMatch(/left \d+ letters of a group on nodes/);
  await start(ONE, TWO);
  await start(TWO, ONE);
  await wait(60);
  await send(alice, `Servers are back ${tag}`);
  forgetLog(carol);
  open(carol);
  await openChat(carol, GROUP);
  for (const what of [`Carol misses this ${tag}`, `Servers are back ${tag}`]) await sees(carol, what);
  expect(log(carol)).not.toMatch(/took \d+ letters of a group/);
  await send(carol, `Carol again ${tag}`);
  await sees(alice, `Carol again ${tag}`);
  await wait(30);
  for (const phone of [alice, carol]) {
    for (const what of [`Without Bob ${tag}`, `Carol knows the new key ${tag}`, `Carol misses this ${tag}`, `Servers are back ${tag}`]) await expect(text(phone, what)).toHaveCount(1);
    await expect(text(phone, /didn’t arrive|are missing/)).toHaveCount(0);
  }
  await expect(text(bob, `Servers are back ${tag}`)).toHaveCount(0);
});
