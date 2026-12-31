import { APP, expect, test, type Phone } from './support/phones';
import { adb, createAccount, inviteLink, openChat, openTab, send, startOver, text } from './support/haydn';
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
const { start, stop, allow, ask, stopAll } = localServers('news');
const both = `${address(ONE)}, ${address(TWO)}`;
const tag = Date.now().toString(36).slice(-4);
const known = nodes.map((node, i) => `${node} operator${i}`);

/** What waits for the nodes, or came from them, is in files that aren't encrypted. They must not say whose it is. */
function expectNoAccountInStore(phone: Phone, account: string, whose: string) {
  const store = Buffer.from(adb(phone, 'shell', `run-as ${APP} sh -c 'cat no_backup/haydn-quilibrium/* | base64 -w 0'`).trim(), 'base64');
  expect(store.length, `${whose} has no store`).toBeGreaterThan(1_000);
  for (const [what, words] of [['number', account], ['number as bytes', Buffer.from(account, 'hex')], ['signed list', '"statements"']] as const)
    expect(store.includes(words), `the store of ${whose} has the real account's ${what}`).toBe(false);
}

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(async ({ phones: { alice, bob } }) => {
  await start(ONE, TWO);
  await start(TWO, ONE);
  for (const phone of [alice, bob]) for (const port of [ONE, TWO]) allow(phone, port);
});
test.afterAll(stopAll);

test('a contact hears of a lost phone from the nodes while no server answers', async ({ phones: { alice, bob } }) => {
  test.setTimeout(540_000);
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
  // The contact list has to be in the backup. The account looks at that every 20 to 50 seconds, on a clock of its own.
  await wait(75);

  adb(alice, 'shell', `am force-stop ${APP}`);
  emptyPhone(bob);
  forgetLog(bob);
  await bob.launchApp(APP);
  writeNodes(bob, known);
  await restoreFrom(bob, 'Bob', words, both, false, true, { open: false });
  await expect.poll(() => log(bob), { timeout: 60_000 }).toContain('left news in 1 of 1 letterboxes');
  // Bob's is the only account whose list of phones changed.
  const [his, ...more] = ask(ONE, 'SELECT DISTINCT account_id FROM account_statements WHERE revision > 1').split('\n');
  expect(his).toMatch(/^[0-9a-f]{64}$/);
  expect(more).toEqual([]);
  expectNoAccountInStore(bob, his, 'Bob');
  await stop(ONE);
  await stop(TWO);

  forgetLog(alice);
  open(alice);
  await expect.poll(() => log(alice), { timeout: 60_000 }).toContain('heard about an account');
  expectNoAccountInStore(alice, his, 'Alice');
  await openTab(alice, 'Chats');
  await text(alice, 'Bob').first().tap();
  // It can only go on once a server is there again. Until then, what she writes waits.
  await send(alice, `For the new phone ${tag}`);
  await expect(text(alice, 'Waiting').first()).toBeVisible({ timeout: 30_000 });
});

test('the servers say the same later, and the chat goes on', async ({ phones: { alice, bob } }) => {
  test.setTimeout(540_000);
  await start(ONE, TWO);
  await start(TWO, ONE);
  for (const phone of [alice, bob]) {
    adb(phone, 'shell', `am force-stop ${APP}`);
    open(phone);
  }
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await expect(text(bob, `For the new phone ${tag}`)).toBeVisible({ timeout: 300_000 });
  await goesOverNodes(alice, bob, `new ${tag}`);
});
