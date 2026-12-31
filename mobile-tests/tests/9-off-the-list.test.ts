import { createServer, request, type Server } from 'node:http';
import { APP, expect, test, type Phone } from './support/phones';
import { createAccount, fill, inviteLink, openChat, openTab, send, startOver, text } from './support/haydn';
import { address, localServers } from './support/local-servers';
import { listKeys, useList } from './support/server-list';

/*
 * A server is taken off the signed list while phones use it. The app puts another one from the list in its place, which has to get
 * the account and the username. Chats go on, and nothing new goes to the old one, although it still runs. First one of our two
 * servers is replaced by a third of ours, then the other one by one of somebody else.
 * Needs an app built with `haydn.listKeys` and HAYDN_LIST_KEYS, so it runs with `set.sh list`. Empties both phones.
 */
test.describe.configure({ mode: 'serial' });
const OURS = 8797, OLD = 8798, NEW = 8799, SCHOOL = 8800;
const all = [OURS, OLD, NEW, SCHOOL];
const MINUTE = 60_000;
const { start, stop, allow, ask, stopAll } = localServers('off-the-list');
const tag = Date.now().toString(36).slice(-5);
const names = { alice: `alice_${tag}`, bob: `bob_${tag}` };
let version = Math.floor(Date.now() / 1000);

/** What each phone asks each server. Servers reach each other without this. */
const asked: { atMs: number; who: string; port: number; what: string }[] = [];
const between: Server[] = [];
async function watch(phone: Phone, who: string, port: number, at: number) {
  const server = createServer((from, answer) => {
    asked.push({ atMs: Date.now(), who, port, what: `${from.method} ${from.url!.split('?')[0].replace(/[0-9a-f]{16,}/g, '{id}')}` });
    const on = request({ host: '127.0.0.1', port, method: from.method, path: from.url, headers: from.headers }, (said) => {
      answer.writeHead(said.statusCode!, said.rawHeaders);
      said.pipe(answer);
    });
    on.on('error', () => answer.destroy());
    answer.on('close', () => on.destroy());
    from.pipe(on);
  });
  server.requestTimeout = 0;
  await new Promise<void>((done, fail) => server.on('error', fail).listen(at, '127.0.0.1', done));
  between.push(server);
  allow(phone, port, at);
}
const askedSince = (port: number, sinceMs: number) => asked.filter((one) => one.port === port && one.atMs >= sinceMs);
function print(title: string, port: number, sinceMs: number) {
  const count = new Map<string, number>();
  for (const { who, what } of askedSince(port, sinceMs)) count.set(`${who} ${what}`, (count.get(`${who} ${what}`) ?? 0) + 1);
  console.log(`OFF ${title}: ${[...count].map(([what, times]) => `${times} x ${what}`).join('; ') || 'nothing'}`);
}

const listed = (ports: number[]) => ports.map((port) => ({ address: address(port), operator: port === SCHOOL ? 'School' : 'Haydn', known: port !== SCHOOL, job: port === SCHOOL ? 'keeps' : undefined }));
const chatsOn = () => all.filter((port) => Number(ask(port, 'SELECT COUNT(*) FROM mirrors')) > 0);
const openAgain = (phone: Phone, name: string) => openChat(phone, name).catch(() => openChat(phone, name));
const status = async (port: number, name: string) => (await fetch(`${address(port)}/v1/handles/${name}`)).status;
const isThere = (phone: Phone, message: string) =>
  expect.poll(() => text(phone, message).count().catch(() => -1), { timeout: 2 * MINUTE }).toBe(1);

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(async ({ phones: { alice, bob } }) => {
  test.skip(!listKeys, 'HAYDN_LIST_KEYS is not set');
  for (const port of all) await start(port, ...all.filter((one) => one !== port));
  for (const port of all) { await watch(alice, 'Alice', port, port + 10_000); await watch(bob, 'Bob', port, port + 20_000); }
});
test.afterAll(async () => {
  for (const server of between) { server.closeAllConnections(); server.close(); }
  await stopAll();
});

async function publish(phone: Phone, name: string) {
  await openTab(phone, 'You');
  await text(phone, 'Username').first().tap();
  await fill(phone.screen.getByRole('textfield').last(), name);
  await phone.screen.keyboard.hide();
  await text(phone, /^Publish/).last().tap();
  await expect(text(phone, `Active: @${name}`).first()).toBeVisible({ timeout: MINUTE });
}

test('two people use our two servers', async ({ phones: { alice, bob } }) => {
  test.setTimeout(8 * MINUTE);
  // Before the account exists, or the servers would count as entered by hand.
  for (const phone of [alice, bob]) await useList(phone, version, listed([OURS, OLD]));
  const servers = [OURS, OLD].map(address).join(', ');
  await createAccount(alice, 'Alice', undefined, servers);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, servers);
  await text(alice, 'Requests (1)').tap({ timeout: MINUTE });
  await text(alice, 'Accept').tap();
  await publish(bob, names.bob);
  await publish(alice, names.alice);
  await openTab(alice, 'Chats');
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await openChat(alice, 'Bob');
  await send(bob, 'Hello');
  await expect(text(alice, 'Hello')).toBeVisible({ timeout: MINUTE });
  await expect.poll(() => chatsOn(), { timeout: 2 * MINUTE }).toEqual([OURS, OLD]);
});

/** The list changes from [stay, gone] to [stay, next]. */
async function replaced(alice: Phone, bob: Phone, stay: number, gone: number, next: number) {
  await bob.terminateApp(APP);
  await send(alice, `Waiting at ${gone}`);
  version += 1;
  const began = Date.now();
  await useList(alice, version, listed([stay, next]));
  await openAgain(alice, 'Bob');
  await expect.poll(() => status(next, names.alice), { timeout: 3 * MINUTE, intervals: [1_000] }).toBe(200);
  console.log(`OFF Alice's username is on ${next} after ${Date.now() - began} ms`);
  await expect.poll(() => chatsOn().filter((port) => port !== gone), { timeout: 5 * MINUTE }).toEqual([stay, next].sort());
  await send(alice, `Without ${gone}`);
  const bobBegan = Date.now();
  await useList(bob, version, listed([stay, next]));
  await openAgain(bob, 'Alice');
  for (const message of [`Waiting at ${gone}`, `Without ${gone}`]) await isThere(bob, message);
  await expect.poll(() => status(next, names.bob), { timeout: 3 * MINUTE, intervals: [1_000] }).toBe(200);
  console.log(`OFF Bob's username is on ${next} after ${Date.now() - bobBegan} ms`);
  await send(bob, `Bob without ${gone}`);
  await expect(text(alice, `Bob without ${gone}`)).toBeVisible({ timeout: MINUTE });

  // The chat is closed there a few minutes later, once everything has been read.
  await expect.poll(() => ask(gone, 'SELECT COUNT(*) FROM closed_groups'), { timeout: 10 * MINUTE, intervals: [10_000] }).toBe('1');
  print(`to ${gone} until the chat was closed there`, gone, began);
  // Alice had to know the new list first. What Bob asked before that has nothing to do with it, because his app was closed.
  const newThere = askedSince(gone, began + 10_000).filter(({ what }) => /^(PUT|POST) \/v1\/(handles|backup|invites)/.test(what));
  expect(newThere, 'something new went to the old server').toEqual([]);

  await new Promise((done) => setTimeout(done, MINUTE));
  const quiet = Date.now();
  await send(alice, `Later without ${gone}`);
  await expect(text(bob, `Later without ${gone}`)).toBeVisible({ timeout: MINUTE });
  await new Promise((done) => setTimeout(done, 3 * MINUTE));
  print(`to ${gone} in three minutes after that`, gone, quiet);
  expect(askedSince(gone, quiet).filter(({ what }) => !what.startsWith('DELETE ')), 'the old server is still asked').toEqual([]);
}

test('a server of ours is taken off, and another one of ours takes its place', async ({ phones: { alice, bob } }) => {
  test.setTimeout(35 * MINUTE);
  await replaced(alice, bob, OURS, OLD, NEW);
});

test('the other one is taken off as well, and one of somebody else takes its place', async ({ phones: { alice, bob } }) => {
  test.setTimeout(35 * MINUTE);
  await replaced(alice, bob, NEW, OURS, SCHOOL);
});

test('without the old servers everything goes on', async ({ phones: { alice, bob } }) => {
  test.setTimeout(8 * MINUTE);
  for (const port of [OURS, OLD]) await stop(port);
  for (const phone of [alice, bob]) { await phone.terminateApp(APP); await phone.launchApp(APP); }
  await openAgain(alice, 'Bob');
  await openAgain(bob, 'Alice');
  await send(bob, 'The old ones are gone');
  await expect(text(alice, 'The old ones are gone')).toBeVisible({ timeout: MINUTE });
  await send(alice, 'And we go on');
  await expect(text(bob, 'And we go on')).toBeVisible({ timeout: MINUTE });
  for (const [phone, name] of [[alice, names.alice], [bob, names.bob]] as const) {
    await openTab(phone, 'You');
    await expect(text(phone, `@${name}`).first()).toBeVisible();
    await expect(text(phone, /Waiting for username/)).not.toBeVisible();
  }
});
