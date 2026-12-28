import { randomBytes } from 'node:crypto';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { addressServer } from './support/address-server';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, arrivesBelow, openChat, openFiles, openTab, pushFile, pushFixture, send, settingsRow, sendNewestPhoto, text } from './support/haydn';
import { open } from './support/quilibrium';

// Needs the chat between Alice and Bob from 1-chat.test.ts. Files go from phone to phone while both are there.
const tag = Date.now().toString(36).slice(-5);
const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
const PORT = 3491;
let address: Awaited<ReturnType<typeof addressServer>>;

test.beforeAll(async ({ phones: { alice, bob } }) => {
  address = await addressServer(PORT);
  for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} sh -c 'echo 10.0.2.2:${PORT} > files/address-servers'`);
});
test.afterAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} rm files/address-servers`);
  await address.stop();
  rmSync(folder, { recursive: true, force: true });
});
const log = (phone: Phone) => adb(phone, 'logcat', '-d', '-s', 'HaydnDirect:*').toString();

test.beforeEach(async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  for (const phone of [alice, bob]) adb(phone, 'logcat', '-c');
});

async function sendFile(phone: Phone, name: string, bytes: number) {
  writeFileSync(join(folder, name), randomBytes(bytes));
  pushFile(phone, join(folder, name), `/sdcard/Download/${name}`);
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Attach photo or file').tap();
  await openFiles(phone);
  await text(phone, name).first().tap();
  await text(phone, 'Send').tap();
}

for (const [from, to, bytes] of [['alice', 'bob', 3_000_000], ['bob', 'alice', 20_000]] as const) {
  test(`${bytes} bytes go straight from ${from} to ${to}`, async ({ phones }) => {
    const [sender, receiver] = [phones[from], phones[to]];
    const name = `straight-${from}-${tag}.bin`;
    const began = Date.now();
    await sendFile(sender, name, bytes);
    await expect(text(receiver, name).last()).toBeVisible({ timeout: 40_000 });
    console.log(`${bytes} bytes after ${Date.now() - began} ms`);
    expect(log(sender)).toMatch(/sent \d+ bytes/);
    expect(log(receiver)).toMatch(/received \d+ bytes/);
    await expect(sender.screen.getByLabel('Attach photo or file')).toBeVisible();
  });
}

test('a photo and a voice note go straight too, and open', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await send(alice, `Photo now ${tag}`);
  await expect(text(bob, `Photo now ${tag}`)).toBeVisible();
  pushFixture(alice, 'photo.png', `/sdcard/Pictures/direct-${tag}.png`);
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await sendNewestPhoto(alice);
  // It only has this name once it is loaded.
  await arrivesBelow(bob, bob.screen.getByLabel('Photo', { exact: true }), `Photo now ${tag}`);
  await expect.poll(() => log(alice), { timeout: 10_000 }).toMatch(/sent \d+ bytes/);

  adb(alice, 'logcat', '-c');
  await alice.screen.getByLabel('Record a voice note').tap();
  await new Promise((done) => setTimeout(done, 3_000));
  await alice.screen.getByLabel('Send voice note').tap();
  await expect.poll(() => log(alice), { timeout: 20_000 }).toMatch(/sent \d+ bytes/);
  await expect(bob.screen.getByLabel('Play voice note').last()).toBeVisible({ timeout: 20_000 });
  await bob.screen.getByLabel('Play voice note').last().tap();
  await expect(bob.screen.getByLabel('Pause voice note')).toBeVisible();
});

test('a file goes over the servers while somebody hides their IP address', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  const flip = async () => {
    await (await settingsRow(bob, 'Hide my IP address from contacts')).tap();
    await openTab(bob, 'Chats');
    await openChat(bob, 'Alice');
  };
  await flip();
  try {
    // The one who hides it offers nothing.
    await sendFile(bob, `hides-${tag}.bin`, 30_000);
    await expect(text(alice, `hides-${tag}.bin`).last()).toBeVisible({ timeout: 40_000 });
    expect(log(alice) + log(bob)).not.toMatch(/sent|received/);
    // Nor do they answer.
    await sendFile(alice, `hidden-${tag}.bin`, 30_000);
    await expect(text(bob, `hidden-${tag}.bin`).last()).toBeVisible({ timeout: 40_000 });
    expect(log(alice)).toContain('goes over the servers');
    expect(log(alice) + log(bob)).not.toMatch(/sent|received/);
  } finally {
    await flip();
  }
});

test('a file for a phone that is off waits on the servers', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  adb(bob, 'shell', `am force-stop ${APP}`);
  const name = `off-${tag}.bin`;
  await sendFile(alice, name, 30_000);
  await expect(text(alice, name).last()).toBeVisible({ timeout: 40_000 });
  expect(log(alice)).not.toMatch(/sent \d/);
  open(bob);
  await openChat(bob, 'Alice');
  await expect(text(bob, name).last()).toBeVisible({ timeout: 60_000 });
});
