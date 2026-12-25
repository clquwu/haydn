import { createServer, request, type Server } from 'node:http';
import { expect, test } from './support/phones';
import { adb, createAccount, lock, openTab, inviteLink, send, servers, text, unlock } from './support/haydn';

// Counts what the app asks a server for. Starts over with two new accounts, and needs a relay on port HAYDN_COUNTED
// that was started with `--public-origin 10.0.2.2:8796`. Everything passes through a counter on port 8796.
const behind = Number(process.env.HAYDN_COUNTED ?? 0);
const PORT = 8796;
let seen: string[] = [];
let waiting = 0;
let server: Server;

test.describe.configure({ mode: 'serial' });
test.beforeAll(async () => {
  test.skip(!behind, 'HAYDN_COUNTED is not set');
  servers('apps');
  server = createServer((from, to) => {
    // Counted when it is asked, because the answer to a question that waits comes much later.
    seen.push(`${from.method} ${(from.url ?? '').split('?')[0].replace(/[0-9a-f]{16,}/g, '*')}`);
    waiting++;
    to.on('close', () => waiting--);
    const out = request({ host: '127.0.0.1', port: behind, method: from.method, path: from.url, headers: from.headers }, (reply) => {
      to.writeHead(reply.statusCode ?? 502, reply.headers);
      reply.pipe(to);
    });
    out.on('error', () => to.destroy());
    to.on('close', () => out.destroy());
    from.pipe(out);
  });
  await new Promise<void>((done) => server.listen(PORT, '127.0.0.1', done));
});
test.afterAll(() => void server?.close());

/** Requests in half a minute, most frequent first. */
async function count(what: string, seconds = 30): Promise<number> {
  seen = [];
  await new Promise((done) => setTimeout(done, seconds * 1000));
  const kinds = new Map<string, number>();
  for (const line of seen) kinds.set(line, (kinds.get(line) ?? 0) + 1);
  console.log(`${what}: ${seen.length} in ${seconds} s\n${[...kinds].sort((a, b) => b[1] - a[1]).map(([kind, n]) => `  ${n} ${kind}`).join('\n')}`);
  return seen.length;
}

test('a phone with nothing to do asks for little', async ({ phones: { alice, bob } }) => {
  test.setTimeout(720_000);
  const relay = `http://10.0.2.2:${PORT}`;
  await createAccount(alice, 'Alice', undefined, relay);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, relay);
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await text(bob, 'Alice').tap();
  await send(bob, 'Counting');
  await expect(text(alice, 'Counting')).toBeVisible();
  await send(alice, 'Counting back');
  await expect(text(bob, 'Counting back')).toBeVisible();

  await bob.screen.pressButton('HOME');
  adb(bob, 'shell', 'am', 'force-stop', 'chat.haydn.app');
  // Alice started the chat, so her phone also answers for its members.
  const chat = await count('The chat is open');
  await openTab(alice, 'Chats');
  const list = await count('The list of chats is open');
  await alice.screen.pressButton('HOME');
  await new Promise((done) => setTimeout(done, 35_000));
  const closed = await count('The app is in the background', 60);
  const stillAsks = waiting;
  lock(alice);
  let locked = 0;
  let locksAsks = 0;
  try {
    await new Promise((done) => setTimeout(done, 15_000));
    locked = await count('The phone is locked', 60);
    locksAsks = waiting;
  } finally {
    await unlock(alice);
  }
  expect(Math.max(chat, list)).toBeLessThan(Number(process.env.HAYDN_MOST ?? 45));
  // A phone that stopped would ask for nothing.
  expect(closed + stillAsks).toBeGreaterThan(0);
  expect(locked + locksAsks).toBeGreaterThan(0);
  // Asking every five seconds would be 12 times or more.
  expect(closed).toBeLessThan(40);
  expect(locked).toBeLessThan(5);
});
