import { randomBytes } from 'node:crypto';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { addressServer } from './support/address-server';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, openChat, openFiles, openTab, pushFile, send, settingsRow, tapAdd, text } from './support/haydn';

/*
 * With three servers, as on real phones: a voice channel, and whether a file shows somebody's address. Needs the chat between
 * Alice and Bob from 1-chat.test.ts. Meant for `set.sh https`, which says at the end whether one of ours was asked directly.
 */
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const HIDE = 'Hide my IP address from contacts';
const MINUTE = 60_000;
const tag = Date.now().toString(36).slice(-5);
const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
const PORT = 3491;
let address: Awaited<ReturnType<typeof addressServer>>;
const ADDRESSES = 'files/address-servers';

test.skip(!process.env.HAYDN_LOCAL_HTTPS, 'needs `set.sh https`');
test.beforeAll(async () => { address = await addressServer(PORT); });
test.afterAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} rm -f ${ADDRESSES}; rm -f /sdcard/Download/addr-*`);
  await address.stop();
  rmSync(folder, { recursive: true, force: true });
});

const direct = (phone: Phone) => adb(phone, 'logcat', '-d', '-s', 'HaydnDirect:*', 'HaydnLarge:*').toString();
const clear = (...phones: Phone[]) => { for (const phone of phones) adb(phone, 'logcat', '-c'); };

async function sendFile(phone: Phone, name: string, bytes: number) {
  writeFileSync(join(folder, name), randomBytes(bytes));
  pushFile(phone, join(folder, name), `/sdcard/Download/${name}`);
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Attach photo or file').tap();
  await openFiles(phone);
  await text(phone, name).first().tap();
  await text(phone, 'Send').tap();
}

async function arrives(from: Phone, to: Phone, name: string) {
  await sendFile(from, name, 30_000);
  await expect(text(to, name).last()).toBeVisible({ timeout: MINUTE });
}

test('a file asks one server for the address, and goes straight when the phones find each other', async ({ phones: { alice, bob } }) => {
  test.setTimeout(6 * MINUTE);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  clear(alice, bob);
  // As on real phones, the app chooses from its list. Two emulators don't reach each other that way, so this one goes over the servers.
  await arrives(alice, bob, `addr-list-${tag}.bin`);
  expect(direct(alice)).toMatch(/asked for its address: answered/);
  expect(address.asked()).toBe(0);
  for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} sh -c 'echo 10.0.2.2:${PORT} > ${ADDRESSES}'`);
  // After one that didn't get through directly, the app doesn't try with each file.
  await expect.poll(async () => {
    clear(alice, bob);
    await arrives(bob, alice, `addr-straight-${Date.now()}.bin`);
    return /sent \d+ bytes/.test(direct(bob));
  }, { timeout: 4 * MINUTE }).toBe(true);
  expect(address.asked()).toBeGreaterThan(0);
});

for (const [who, other] of [['alice', 'Bob'], ['bob', 'Alice']] as const) {
  test(`nobody is asked for an address while ${who} hides it`, async ({ phones }) => {
    test.setTimeout(6 * MINUTE);
    const { alice, bob } = phones;
    const hider = phones[who];
    const flip = async () => {
      await (await settingsRow(hider, HIDE)).tap();
      await openTab(hider, 'Chats');
      await openChat(hider, other);
    };
    await flip();
    try {
      for (const phone of [alice, bob]) adb(phone, 'shell', `run-as ${APP} rm -f ${ADDRESSES}`);
      clear(alice, bob);
      const before = address.asked();
      // Theirs first: they offer nothing, so the other phone doesn't look for an address either.
      const friend = hider === alice ? bob : alice;
      await arrives(hider, friend, `addr-hides-${who}-${tag}.bin`);
      for (const phone of [alice, bob]) expect(direct(phone)).not.toMatch(/asked for its address|(sent|received) \d+ bytes/);
      // The other one may offer, and asks for its own address. The hidden phone doesn't answer and asks nobody.
      await arrives(friend, hider, `addr-offered-${who}-${tag}.bin`);
      expect(direct(hider)).not.toMatch(/asked for its address|(sent|received) \d+ bytes/);
      expect(direct(friend)).not.toMatch(/(sent|received) \d+ bytes/);
      expect(address.asked()).toBe(before);
    } finally {
      await flip();
    }
  });
}

test('two people talk in a voice channel, and messages arrive meanwhile', async ({ phones: { alice, bob } }) => {
  test.setTimeout(8 * MINUTE);
  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), `Three ${tag}`);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap({ timeout: MINUTE });
  const id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await alice.screen.getByLabel('Close Invite people').tap();
  await bob.openUrl(`haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`);
  await text(bob, 'Join Space').last().tap();
  await expect(text(bob, '2 members')).toBeVisible({ timeout: MINUTE });
  clear(alice, bob);
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    await text(phone, 'town-hall').first().tap();
  }
  for (const phone of [alice, bob]) await expect(text(phone, /1 peer/)).toBeVisible({ timeout: MINUTE });
  await expect(text(alice, 'Muted')).toHaveCount(2);
  await bob.screen.getByLabel('Unmute').tap();
  await expect(text(alice, 'Muted')).toHaveCount(1);
  // The servers for calls answered through the one in between.
  for (const phone of [alice, bob]) expect(adb(phone, 'logcat', '-d', '-s', 'HaydnCalls:*').toString()).toMatch(/servers for a voice channel: [1-9]/);
  await openChat(alice, 'Bob');
  await send(alice, `Meanwhile ${tag}`);
  await openTab(bob, 'Chats');
  await expect(text(bob, `Meanwhile ${tag}`).first()).toBeVisible({ timeout: MINUTE });
  for (const phone of [bob, alice]) {
    await openTab(phone, 'Spaces');
    await phone.screen.getByLabel('Leave voice channel').tap();
    await expect(text(phone, 'Voice connected')).not.toBeVisible();
  }
});
