import { APP, expect, test, type Phone } from './support/phones';
import { moveClocks, restoreClocks } from './support/clock';
import { adb, openChat, send, servers, text } from './support/haydn';
import { forgetLog, goesOverNodes, log, open, talk, wait, writeNodes } from './support/quilibrium';

test.describe.configure({ mode: 'serial' });

// Needs the private chat from 1-chat.test.ts and private Quilibrium nodes on this computer, see 5-quilibrium.test.ts. The
// phones' clocks are moved for it, so nothing should follow that needs the chat to be new.
const nodes = (process.env.HAYDN_QUIL_NODES ?? '').split(',').filter(Boolean);
test.skip(!nodes.length || nodes.some((node) => !node.startsWith('10.0.2.2:')), 'no private nodes');

const DAY = 24 * 60;
const tag = Date.now().toString(36).slice(-4);

/** Both phones were off, and are switched on that many days later. */
async function later(phones: Phone[], days: number) {
  for (const phone of phones) adb(phone, 'shell', `am force-stop ${APP}`);
  moveClocks(phones, days * DAY);
  phones.forEach(forgetLog);
  phones.forEach(open);
}

test.afterAll(({ phones: { alice, bob } }) => {
  restoreClocks([alice, bob]);
  servers('servers');
});

test('a chat goes on for weeks without any server of Haydn', async ({ phones: { alice, bob } }) => {
  test.setTimeout(900_000);
  [alice, bob].forEach((phone) => writeNodes(phone, nodes.map((node, i) => `${node} operator${i}`)));
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await goesOverNodes(alice, bob, tag);
  servers('stop', 'relay');
  servers('stop', 'relay2');
  await wait(20);
  for (const days of [2, 6, 9, 13, 17, 21, 25, 29]) {
    await later([alice, bob], days);
    await openChat(alice, 'Bob');
    await openChat(bob, 'Alice');
    await talk(alice, bob, `Day ${days} ${tag}`, 90_000);
    await talk(bob, alice, `Still there on day ${days} ${tag}`, 90_000);
  }
});

test('after a month it waits for a server, and then goes on', async ({ phones: { alice, bob } }) => {
  test.setTimeout(400_000);
  await later([alice, bob], 31);
  await openChat(alice, 'Bob');
  await send(alice, `Too long ${tag}`);
  await wait(45);
  expect(log(alice)).not.toContain('sent to nodes');
  await openChat(bob, 'Alice');
  await expect(text(bob, `Too long ${tag}`)).not.toBeVisible();
  for (const phone of [alice, bob]) adb(phone, 'shell', `am force-stop ${APP}`);
  restoreClocks([alice, bob]);
  servers('servers');
  await wait(5);
  [alice, bob].forEach(open);
  await openChat(bob, 'Alice');
  await expect(text(bob, `Too long ${tag}`).last()).toBeVisible({ timeout: 120_000 });
});
