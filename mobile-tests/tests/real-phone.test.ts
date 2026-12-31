import { randomBytes } from 'node:crypto';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { isTalking, talks } from './support/calls';
import { expect, type Phone } from './support/phones';
import { openActions, openChat, openTab, send, text } from './support/haydn';
import type { RealPhone } from './support/real';
import { ask, befriendRealPhone, onRealPhone, test } from './support/real-phones';

// By hand, on a phone that has a build with -Phaydn.testCopy=true -Phaydn.shrinkDebug=true. Set HAYDN_REAL_PHONE=<serial>, and
// - for the live servers: HAYDN_RELAY_URL with both addresses. Nothing on the servers is changed, stopped or filled.
// - for local ones: HAYDN_HOST=127.0.0.1, with `adb reverse` on both phones for their ports.
// Mobilewright starts a helper on every phone it sees, so everything but this phone uses another adb server:
// `adb -P 5038 --one-device none nodaemon server`, and ANDROID_ADB_SERVER_PORT=5038.
// Lines that start with >>> say what the person beside the phone does. Set HAYDN_HANDS=1 if there is one.
const tag = Date.now().toString(36).slice(-4);
const timer = /^\d\d:\d\d$/;
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const hands = !!process.env.HAYDN_HANDS;

onRealPhone();

/** The last thing that Android noted about the microphone and the test copy, and nothing about other apps. */
const microphone = (real: RealPhone) => real.shell("dumpsys audio | grep -F 'pack:chat.haydn.app.test' | grep ' rec ' | tail -1").trim();

test('a real phone answers an invite', async ({ phones: { alice, real } }) => {
  test.setTimeout(240_000);
  await befriendRealPhone(alice, real);
});

test('messages go both ways, and the chat is there after a restart', async ({ phones: { alice, real } }) => {
  test.setTimeout(180_000);
  if (real.find('Attach photo or file').length === 0) await real.tap('Alice');
  await send(alice, `To the real phone ${tag}`);
  await real.see(`To the real phone ${tag}`);
  await real.send(`From the real phone ${tag}`);
  await expect(text(alice, `From the real phone ${tag}`)).toBeVisible();
  await openActions(alice, `From the real phone ${tag}`);
  await text(alice, '👍').tap();
  await real.see(/👍/);
  real.stop();
  await send(alice, `While closed ${tag}`);
  const since = Date.now();
  real.open();
  await real.see('Alice', 60);
  console.log(`Real phone: opened again, chats seen in ${Math.round((Date.now() - since) / 100) / 10} s`);
  if (real.find('Attach photo or file').length === 0) await real.tap('Alice');
  await real.see(`While closed ${tag}`, 60);
  expect(real.find(`To the real phone ${tag}`).length).toBe(1);
});

test('a voice note from the real microphone arrives and plays', async ({ phones: { alice, real } }) => {
  test.setTimeout(120_000);
  await real.hideKeyboard();
  await real.tap(/^Record a voice/);
  await real.see(/^Recording/);
  await wait(5);
  const heard = microphone(real);
  console.log(`Real phone: microphone seen in use: ${heard}`);
  expect(heard).toMatch(/ rec (start|update).* not silenced /);
  await real.tap('Review recording');
  await real.see(/^Review voice note/);
  await real.tap('Send voice note');
  await expect(alice.screen.getByLabel('Play voice note').last()).toBeVisible({ timeout: 60_000 });
  await alice.screen.getByLabel('Play voice note').last().tap();
  await expect(alice.screen.getByLabel('Pause voice note').last()).toBeVisible();
});

for (const [kind, from] of [['Audio', 'alice'], ['Video', 'real']] as const) test(`${kind.toLowerCase()} call with the real phone`, async ({ phones: { alice, real } }) => {
  test.setTimeout(180_000);
  await openTab(alice, 'Chats');
  await openChat(alice, 'Rita');
  await alice.screen.keyboard.hide();
  await real.hideKeyboard();
  if (from === 'alice') {
    await alice.screen.getByLabel(`${kind} call`).tap();
    await real.tap(`Answer with ${kind.toLowerCase()}`, 45);
  } else {
    await real.tap(`${kind} call`);
    await alice.screen.getByLabel(`Answer with ${kind.toLowerCase()}`).tap({ timeout: 45_000 });
  }
  await talks(alice);
  await real.see(timer, 45);
  await wait(8);
  const heard = microphone(real);
  console.log(`Real phone: in the ${kind} call seen in the list: ${heard}`);
  expect(heard).toMatch(/ rec (start|update).* not silenced /);
  if (kind === 'Video') {
    const cameras = real.shell('dumpsys media.camera | grep -iE "Client Package|Device .* is open|chat.haydn"');
    expect(cameras).toContain('chat.haydn.app.test');
    await real.tap('Switch camera');
    await wait(3);
  }
  await talks(alice);
  await alice.screen.getByLabel('End call').tap();
  await real.see('Attach photo or file');
});

/** Both have the chat open and no keyboard. */
async function inChat(alice: Phone, real: RealPhone) {
  await openTab(alice, 'Chats');
  await openChat(alice, 'Rita');
  await alice.screen.keyboard.hide();
  await real.hideKeyboard();
  if (real.find('Attach photo or file').length === 0) await real.tap('Alice');
}

test('a photo, a video and a large file arrive from the real phone', async ({ phones: { alice, real } }) => {
  test.skip(!hands, 'needs somebody who chooses them');
  test.setTimeout(900_000);
  await inChat(alice, real);
  const name = `haydn-test-${tag}.bin`;
  const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
  try {
    writeFileSync(join(folder, name), randomBytes(100 * 1024 * 1024));
    real.adb('push', join(folder, name), `/sdcard/Download/${name}`);
    const steps = [
      ['+, then Photo. Choose a photo that anybody may see, and send it', () => alice.screen.getByLabel('Photo', { exact: true }).last()],
      ['+, then Photo. Choose a video of up to a minute that anybody may see, and send it', () => alice.screen.getByLabel(/^Video, /).last()],
      [`+, then File. Choose ${name} under Downloads, and send it`, () => text(alice, name).last()],
    ] as const;
    for (const [what, arrived] of steps) {
      ask(what);
      const since = Date.now();
      await expect(arrived()).toBeVisible({ timeout: 280_000 });
      console.log(`Real phone: seen in ${Math.round((Date.now() - since) / 1000)} s, with the choosing: ${what}`);
    }
  } finally {
    rmSync(folder, { recursive: true });
    real.shell(`rm -f '/sdcard/Download/${name}'`);
  }
});

for (const headset of ['Bluetooth', 'wired']) test(`a call with a ${headset} headset`, async ({ phones: { alice, real } }) => {
  test.skip(!hands, 'needs somebody who listens');
  test.setTimeout(240_000);
  await inChat(alice, real);
  ask(`connect the ${headset} headset, answer the call and say something. It ends after a minute. If there is no such headset, decline`);
  await wait(20);
  await alice.screen.getByLabel('Audio call').tap();
  await expect.poll(async () => (await isTalking(alice)) || (await alice.screen.getByLabel('Attach photo or file').isVisible()), { timeout: 60_000 }).toBe(true);
  if (!(await isTalking(alice))) test.skip(true, 'no such headset');
  await wait(60);
  console.log(`Real phone: sound seen in ${real.shell("dumpsys audio | grep -m3 -E 'mActiveCommunicationDevice|Active communication device|preferredDevice'").trim()}`);
  await talks(alice);
  await alice.screen.getByLabel('End call').tap();
  await real.see('Attach photo or file');
});

test('a GIF from the keyboard of the real phone', async ({ phones: { alice, real } }) => {
  test.skip(!hands, 'needs somebody who types');
  test.setTimeout(200_000);
  await inChat(alice, real);
  ask('tap the message field, then the GIF button of the keyboard. Choose a GIF and send it');
  await expect(alice.screen.getByLabel('Animated GIF').last()).toBeVisible({ timeout: 180_000 });
});

test('messages and a call go on over mobile data', async ({ phones: { alice, real } }) => {
  test.skip(!hands || !process.env.HAYDN_RELAY_URL, 'needs the live servers and somebody who turns Wi-Fi off');
  test.setTimeout(420_000);
  await inChat(alice, real);
  const onWifi = () => /WIFI/.test(real.shell("dumpsys connectivity | grep -m1 -oE 'Transports: (WIFI|CELLULAR)'"));
  ask('turn Wi-Fi off. Leave the cable in');
  await expect.poll(onWifi, { timeout: 120_000 }).toBe(false);
  await send(alice, `Over mobile data ${tag}`);
  await real.see(`Over mobile data ${tag}`, 60);
  await real.send(`Mobile answer ${tag}`);
  await expect(text(alice, `Mobile answer ${tag}`)).toBeVisible({ timeout: 60_000 });
  await inChat(alice, real);
  await alice.screen.getByLabel('Audio call').tap();
  await real.tap('Answer with audio', 45);
  await talks(alice, 60_000);
  ask('turn Wi-Fi on again');
  await expect.poll(onWifi, { timeout: 120_000 }).toBe(true);
  await wait(20);
  await talks(alice);
  await alice.screen.getByLabel('End call').tap();
});
