import { connect, createServer, type Socket } from 'node:net';
import { expect, test } from './support/phones';
import { arrivesBelow, fill, openChat, openTab, pushFixture, send, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts and `turnserver`. A SOCKS5 proxy on this computer, which counts what goes through it.
const PORT = 8794;
const tag = Date.now().toString(36).slice(-4);
let opened = 0;
const ports: number[] = [];
const sockets = new Set<Socket>();

const proxy = createServer((phone) => {
  const drop = () => { phone.destroy(); };
  sockets.add(phone.on('error', drop).on('close', () => sockets.delete(phone)));
  let step: 'hello' | 'password' | 'where' | 'done' = 'hello';
  let bytes = Buffer.alloc(0);
  const read = (more: Buffer) => {
    bytes = Buffer.concat([bytes, more]);
    if (step === 'hello' && bytes.length >= 2 && bytes.length >= 2 + bytes[1]) {
      const password = bytes.subarray(2, 2 + bytes[1]).includes(2);
      bytes = bytes.subarray(2 + bytes[1]);
      step = password ? 'password' : 'where';
      phone.write(Buffer.from([5, password ? 2 : 0]));
    }
    if (step === 'password' && bytes.length >= 2) {
      const user = 2 + bytes[1];
      if (bytes.length < user + 1 || bytes.length < user + 1 + bytes[user]) return;
      bytes = bytes.subarray(user + 1 + bytes[user]);
      step = 'where';
      phone.write(Buffer.from([1, 0]));
    }
    if (step === 'where' && bytes.length >= 5) {
      const long = bytes[3] === 1 ? 4 : bytes[3] === 3 ? 1 + bytes[4] : 16;
      if (bytes.length < 4 + long + 2) return;
      const port = bytes.readUInt16BE(4 + long);
      const rest = bytes.subarray(4 + long + 2);
      step = 'done';
      phone.off('data', read).pause();
      // The phone's name for this computer, whatever it is.
      const server = connect(port, '127.0.0.1', () => {
        opened++;
        ports.push(port);
        phone.write(Buffer.from([5, 0, 0, 1, 0, 0, 0, 0, 0, 0]));
        if (rest.length) server.write(rest);
        phone.pipe(server).pipe(phone);
      }).on('error', drop).on('close', drop);
      phone.on('close', () => server.destroy());
    }
  };
  phone.on('data', read);
});

test.beforeAll(() => new Promise<void>((done) => proxy.listen(PORT, '127.0.0.1', done)));
test.afterAll(() => { for (const socket of sockets) socket.destroy(); proxy.close(); });

test('messages and files go through a proxy, and nothing goes around it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(420_000);
  const setProxy = async (value: string) => {
    await openTab(alice, 'You');
    await text(alice, /^Network/).first().scrollIntoViewIfNeeded();
    await text(alice, /^Network/).first().tap();
    await fill(alice.screen.getByRole('textfield').first(), value);
    await alice.screen.keyboard.hide();
    await text(alice, 'Save network settings').scrollIntoViewIfNeeded();
    await text(alice, 'Save network settings').tap();
    await expect(text(alice, 'Save network settings')).not.toBeVisible({ timeout: 30_000 });
  };
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await setProxy(`10.0.2.2:${PORT}`);
  try {
    await openTab(alice, 'Chats');
    await openChat(alice, 'Bob');
    await send(alice, `By proxy ${tag}`);
    await expect(text(bob, `By proxy ${tag}`)).toBeVisible({ timeout: 45_000 });
    expect(opened).toBeGreaterThan(0);
    await send(bob, `Back by proxy ${tag}`);
    await expect(text(alice, `Back by proxy ${tag}`)).toBeVisible({ timeout: 45_000 });

    const photo = `/sdcard/Pictures/proxy-${tag}.png`;
    pushFixture(alice, 'photo.png', photo);
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Attach photo or file').tap();
    await text(alice, 'Photo').tap();
    await text(alice, /^(Photo|GIF|Animated).* taken on/i).first().tap();
    await arrivesBelow(bob, bob.screen.getByLabel('Photo', { exact: true }), `Back by proxy ${tag}`, 60_000);

    // Calls go through it too, so the other phone never sees an address of this one.
    ports.length = 0;
    await alice.screen.getByLabel('Audio call').tap();
    await bob.screen.getByLabel('Answer with audio').tap();
    for (const phone of [alice, bob]) await expect(text(phone, /^\d\d:\d\d$/)).toBeVisible({ timeout: 45_000 });
    await expect(text(alice, /Direct connections allowed/)).not.toBeVisible();
    expect(ports).toContain(3478);
    await alice.screen.getByLabel('End call').tap();
    for (const phone of [alice, bob]) await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 45_000 });

    // The proxy stops: nothing gets out, until it is back.
    proxy.close();
    for (const socket of sockets) socket.destroy();
    await send(alice, `Without the proxy ${tag}`);
    await new Promise((done) => setTimeout(done, 25_000));
    await expect(text(bob, `Without the proxy ${tag}`)).not.toBeVisible();
    await new Promise<void>((done) => proxy.listen(PORT, '127.0.0.1', done));
    await expect(text(bob, `Without the proxy ${tag}`)).toBeVisible({ timeout: 90_000 });
  } finally {
    // Alice stays offline for every later test otherwise.
    await setProxy('');
  }
});
