import { expect, test, type Phone } from './support/phones';
import { createAccount, field, fill, inviteLink, openChat, openTab, startOver, text } from './support/haydn';
import { forgetLog, log, talk, turn, wait, writeNodes } from './support/quilibrium';

test.describe.configure({ mode: 'serial' });

// Chats that are set up over nodes. Empties both phones. Needs private Quilibrium nodes on this computer, see 5-quilibrium.test.ts.
const nodes = (process.env.HAYDN_QUIL_NODES ?? '').split(',').filter(Boolean);
/** Their processes on this computer, to freeze them. */
const processes = (process.env.HAYDN_QUIL_PIDS ?? '').split(' ').filter(Boolean).map(Number);
test.skip(!nodes.length || nodes.some((node) => !node.startsWith('10.0.2.2:')), 'no private nodes');

const tag = Date.now().toString(36).slice(-4);
const known = nodes.map((node, i) => `${node} operator${i}`);
/** With HAYDN_QUIL_LISTED, the app only has the nodes from the signed list that it was built with. */
const tell = (phone: Phone) => process.env.HAYDN_QUIL_LISTED ? undefined : writeNodes(phone, known);
const BEGINS = 'a new chat begins on nodes';

/** Both phones are new, and know the nodes before anybody asks for a chat. Ends with the request at Alice. */
async function newPeople(alice: Phone, bob: Phone, hello: string) {
  await startOver(alice, bob);
  await createAccount(alice, 'Alice');
  tell(alice);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  tell(bob);
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello });
  await text(alice, 'Requests (1)').tap();
  await expect(text(alice, hello)).toBeVisible();
  [alice, bob].forEach(forgetLog);
}

/** Until both can write, in seconds. */
async function accept(alice: Phone, bob: Phone, timeout = 60_000) {
  const started = Date.now();
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await Promise.all([alice, bob].map((phone) => expect(text(phone, 'Only people in this chat can read messages')).toBeVisible({ timeout })));
  return (Date.now() - started) / 1_000;
}

test('a new chat is set up over nodes', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await newPeople(alice, bob, `Hi ${tag}`);
  console.log(`set up after ${await accept(alice, bob)} s`);
  await talk(bob, alice, `First ${tag}`);
  await talk(alice, bob, `Second ${tag}`);
  for (const phone of [alice, bob]) {
    expect(log(phone)).toContain(BEGINS);
    expect(log(phone)).toContain('sent to nodes');
    expect(log(phone)).not.toContain('sent by server');
  }
});

test('it goes on over the servers after somebody turns Quilibrium off', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await turn(alice, false);
  await openChat(alice, 'Bob');
  await wait(10);
  [alice, bob].forEach(forgetLog);
  await talk(alice, bob, `Servers ${tag}`);
  await talk(bob, alice, `Servers too ${tag}`);
  for (const phone of [alice, bob]) expect(log(phone)).not.toContain('sent to nodes');
  await turn(alice, true);
});

test('the servers take over when no node answers during the setup', async ({ phones: { alice, bob } }) => {
  test.skip(!processes.length, 'their processes are not known');
  test.setTimeout(420_000);
  await newPeople(alice, bob, `Hello ${tag}`);
  try {
    processes.forEach((id) => process.kill(id, 'SIGSTOP'));
    console.log(`set up after ${await accept(alice, bob, 180_000)} s without nodes`);
    expect(log(alice)).toContain('sent by server');
    await talk(bob, alice, `Still here ${tag}`, 60_000);
  } finally {
    processes.forEach((id) => process.kill(id, 'SIGCONT'));
  }
  await wait(5);
  await talk(alice, bob, `Back ${tag}`, 60_000);
});

test('a request to a username begins a chat over nodes too', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await startOver(alice, bob);
  await createAccount(alice, 'Alice');
  await createAccount(bob, 'Bob');
  [alice, bob].forEach(tell);
  const name = `new_${tag}`;
  await openTab(alice, 'You');
  await text(alice, 'Username').first().tap();
  await fill(alice.screen.getByRole('textfield').last(), name);
  await alice.screen.keyboard.hide();
  await text(alice, /^Publish/).last().tap();
  await expect(text(alice, `Active: @${name}`).first()).toBeVisible({ timeout: 30_000 });
  [alice, bob].forEach(forgetLog);
  await bob.screen.getByLabel('New chat').tap();
  await text(bob, 'Join').first().tap();
  await fill(field(bob), `@${name}`);
  await bob.screen.keyboard.hide();
  await text(bob, `Send request to @${name}`).tap();
  await openTab(alice, 'Chats');
  await text(alice, '1 contact request').tap({ timeout: 60_000 });
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await talk(bob, alice, `By name ${tag}`, 60_000);
  await talk(alice, bob, `And back ${tag}`);
  for (const phone of [alice, bob]) {
    expect(log(phone)).toContain(BEGINS);
    expect(log(phone)).not.toContain('sent by server');
  }
});
