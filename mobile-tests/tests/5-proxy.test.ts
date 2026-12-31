import { talks } from './support/calls';
import { expect, test } from './support/phones';
import { arrivesBelow, fill, openChat, openTab, pushFixture, send, text, sendNewestPhoto } from './support/haydn';
import { TestProxy } from './support/proxy';

// Needs the chat from 1-chat.test.ts and `turnserver`. A SOCKS5 proxy on this computer, which counts what goes through it.
const PORT = 8794;
const tag = Date.now().toString(36).slice(-4);
const proxy = new TestProxy(PORT);

test.beforeAll(() => proxy.listen());
test.afterAll(() => proxy.stop());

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
    expect(proxy.opened).toBeGreaterThan(0);
    await send(bob, `Back by proxy ${tag}`);
    await expect(text(alice, `Back by proxy ${tag}`)).toBeVisible({ timeout: 45_000 });

    const photo = `/sdcard/Pictures/proxy-${tag}.png`;
    pushFixture(alice, 'photo.png', photo);
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Attach photo or file').tap();
    await text(alice, 'Photo').tap();
    await sendNewestPhoto(alice);
    await arrivesBelow(bob, bob.screen.getByLabel('Photo', { exact: true }), `Back by proxy ${tag}`, 60_000);

    // Calls go through it too, so the other phone never sees an address of this one.
    proxy.ports.length = 0;
    await alice.screen.getByLabel('Audio call').tap();
    await bob.screen.getByLabel('Answer with audio').tap();
    for (const phone of [alice, bob]) await talks(phone, 45_000);
    await expect(text(alice, /Direct connections allowed/)).not.toBeVisible();
    expect(proxy.ports).toContain(3478);
    await alice.screen.getByLabel('End call').tap();
    for (const phone of [alice, bob]) await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 45_000 });

    // The proxy stops: nothing gets out, until it is back.
    proxy.stop();
    await send(alice, `Without the proxy ${tag}`);
    await new Promise((done) => setTimeout(done, 25_000));
    await expect(text(bob, `Without the proxy ${tag}`)).not.toBeVisible();
    await proxy.listen();
    await expect(text(bob, `Without the proxy ${tag}`)).toBeVisible({ timeout: 90_000 });
  } finally {
    // Alice stays offline for every later test otherwise.
    await setProxy('');
  }
});
