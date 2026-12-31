import { randomBytes } from 'node:crypto';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { addressServer } from './support/address-server';
import { talks } from './support/calls';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, createAccount, inviteLink, openChat, openFiles, pushFile, startOver, text } from './support/haydn';
import { open, talk } from './support/quilibrium';

/*
 * The first minutes of a chat. Each phone checks the other one's account with a server 2 to 12 minutes after the chat began.
 * Until then calls and files go through a server, so that nobody gets an IP address from a phone that may have been removed.
 * Empties both phones, and takes about 15 minutes.
 */
test.describe.configure({ mode: 'serial' });
const tag = Date.now().toString(36).slice(-4);
const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
const PORT = 3492;
let address: Awaited<ReturnType<typeof addressServer>>;
let began = 0;

test.beforeAll(async () => { address = await addressServer(PORT); });
test.afterAll(async () => { await address.stop(); rmSync(folder, { recursive: true, force: true }); });

const stop = (phone: Phone) => adb(phone, 'shell', `am force-stop ${APP}`);
const direct = (phone: Phone) => adb(phone, 'logcat', '-d', '-s', 'HaydnDirect:*').toString();

async function sendFile(from: Phone, to: Phone, name: string) {
  for (const phone of [from, to]) adb(phone, 'logcat', '-c');
  writeFileSync(join(folder, name), randomBytes(30_000));
  pushFile(from, join(folder, name), `/sdcard/Download/${name}`);
  await from.screen.keyboard.hide();
  await from.screen.getByLabel('Attach photo or file').tap();
  await openFiles(from);
  await text(from, name).first().tap();
  await text(from, 'Send').tap();
  await expect(text(to, name).last()).toBeVisible({ timeout: 60_000 });
}

test('a request is accepted while the other app is closed, and the chat is there once it opens', async ({ phones: { alice, bob } }) => {
  test.setTimeout(420_000);
  await startOver(alice, bob);
  for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} sh -c 'rm -f files/records-soon; mkdir -p files; echo 10.0.2.2:${PORT} > files/address-servers'`);
  await createAccount(alice, 'Alice');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await bob.screen.keyboard.hide();
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  stop(alice);
  await createAccount(bob, 'Bob', { hello: `Hi ${tag}` });
  // The request has to be on the server first.
  await new Promise((done) => setTimeout(done, 5_000));
  stop(bob);

  open(alice);
  await text(alice, /^(1 contact request|Requests \(1\))$/).tap({ timeout: 60_000 });
  await text(alice, 'Accept').tap();
  // The rest needs Bob's phone too.
  await expect(text(alice, 'Your messages will wait on this phone until setup finishes')).toBeVisible({ timeout: 60_000 });
  await new Promise((done) => setTimeout(done, 5_000));
  stop(alice);

  // And from here on Alice's again. Until then Bob doesn't have her name.
  open(bob);
  await expect(text(bob, /^(New contact|Alice)$/).first()).toBeVisible({ timeout: 60_000 });
  await new Promise((done) => setTimeout(done, 5_000));
  open(alice);
  await openChat(alice, 'Bob');
  await expect(text(bob, 'Alice').first()).toBeVisible({ timeout: 90_000 });
  await openChat(bob, 'Alice');
  for (const phone of [alice, bob]) await expect(text(phone, 'Only people in this chat can read messages')).toBeVisible({ timeout: 90_000 });
  began = Date.now();
  await talk(bob, alice, `First ${tag}`, 60_000);
  await talk(alice, bob, `Second ${tag}`, 60_000);
});

test('a call and a file right after the first message work, and go through a server', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  const before = address.asked();
  await sendFile(alice, bob, `early-${tag}.bin`);
  expect(direct(alice) + direct(bob)).not.toMatch(/sent \d|received \d/);
  await bob.screen.getByLabel('Audio call').tap();
  await alice.screen.getByLabel('Answer with audio').tap({ timeout: 45_000 });
  for (const phone of [alice, bob]) await talks(phone, 45_000);
  await bob.screen.getByLabel('End call').tap();
  for (const phone of [alice, bob]) await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 45_000 });
  // Nobody had to know their own address for it.
  expect(address.asked()).toBe(before);
  // Otherwise this says nothing: the check may be over by now.
  expect(Date.now() - began).toBeLessThan(120_000);
});

test('after the check, files go straight', async ({ phones: { alice, bob } }) => {
  test.setTimeout(1_200_000);
  for (let n = 1; ; n++) {
    await new Promise((done) => setTimeout(done, 90_000));
    await sendFile(alice, bob, `later${n}-${tag}.bin`);
    if (/sent \d/.test(direct(alice)) && /received \d/.test(direct(bob))) break;
    // 12 minutes, and up to three more because the apps were closed when it was due.
    expect(Date.now() - began).toBeLessThan(16 * 60_000);
  }
  console.log(`straight after ${Math.round((Date.now() - began) / 1_000)} s`);
});
