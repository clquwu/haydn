import { APP, expect, test } from './support/phones';
import { adb, createAccount, inviteLink, openChat, openTab, startOver, text } from './support/haydn';
import { address, localServers } from './support/local-servers';
import { forgetLog, goesOverNodes, log, open, wait, writeNodes } from './support/quilibrium';
import { emptyPhone, readWords, restoreFrom } from './support/restore';

test.describe.configure({ mode: 'serial' });

// Somebody loses a phone while their contact can't ask any server. Empties both phones and has servers of its own. Needs
// private Quilibrium nodes on this computer, see 5-quilibrium.test.ts.
const nodes = (process.env.HAYDN_QUIL_NODES ?? '').split(',').filter(Boolean);
test.skip(!nodes.length || nodes.some((node) => !node.startsWith('10.0.2.2:')), 'no private nodes');

const ONE = 8797;
const TWO = 8798;
const { start, stop, allow, stopAll } = localServers('news');
const both = `${address(ONE)}, ${address(TWO)}`;
const tag = Date.now().toString(36).slice(-4);
const known = nodes.map((node, i) => `${node} operator${i}`);

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(async ({ phones: { alice, bob } }) => {
  await start(ONE, TWO);
  await start(TWO, ONE);
  for (const phone of [alice, bob]) for (const port of [ONE, TWO]) allow(phone, port);
});
test.afterAll(stopAll);

test('a contact hears of a lost phone from the nodes while no server answers', async ({ phones: { alice, bob } }) => {
  test.setTimeout(420_000);
  await createAccount(alice, 'Alice', undefined, both);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, both);
  for (const phone of [alice, bob]) writeNodes(phone, known);
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await goesOverNodes(alice, bob, tag);
  const words = await readWords(bob);
  // The contact list has to be in the backup.
  await wait(15);

  adb(alice, 'shell', `am force-stop ${APP}`);
  emptyPhone(bob);
  forgetLog(bob);
  await bob.launchApp(APP);
  writeNodes(bob, known);
  await restoreFrom(bob, 'Bob', words, both, false, true, { open: false });
  await expect.poll(() => log(bob), { timeout: 60_000 }).toContain('left news in 1 of 1 letterboxes');
  await stop(ONE);
  await stop(TWO);

  forgetLog(alice);
  open(alice);
  await expect.poll(() => log(alice), { timeout: 60_000 }).toContain('heard about an account');
  await openTab(alice, 'Chats');
  await text(alice, 'Bob').first().tap();
  await expect(text(alice, 'Device changed. Sending paused')).toBeVisible({ timeout: 30_000 });
});

test('the servers say the same later, and a new chat works', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await start(ONE, TWO);
  await start(TWO, ONE);
  for (const phone of [alice, bob]) {
    adb(phone, 'shell', `am force-stop ${APP}`);
    open(phone);
  }
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await text(bob, /^Send (private )?request$/).tap();
  await text(alice, 'Requests (1)').tap({ timeout: 60_000 });
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await goesOverNodes(alice, bob, `new ${tag}`);
});
