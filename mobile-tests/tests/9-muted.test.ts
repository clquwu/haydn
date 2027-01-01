import { talks } from './support/calls';
import { expect, test, type Phone } from './support/phones';
import { adb, lock, openChat, openTab, text, unlock } from './support/haydn';
import { crashes, joinVoice, traffic, wait } from './support/sound';

/*
 * A muted phone sends no sound at all. Needs the chat from 1-chat and the Space from 4-groups-spaces.
 * Both phones start each measurement muted, so what one of them gets comes from the other one.
 */
const MUTE = 'Mute microphone', UNMUTE = 'Unmute microphone';
const SOUND = 25; // packets a second. 20 ms Opus sends about 50 packets/s when unmuted, fewer than 10 when muted.
const press = (phone: Phone, label: string) => phone.screen.getByLabel(label).tap();

async function call(from: Phone, to: Phone, kind: 'Audio' | 'Video' = 'Audio') {
  await press(from, `${kind} call`);
  await press(to, `Answer with ${kind.toLowerCase()}`);
  await talks(from);
  await talks(to);
}
async function hangUp(from: Phone, to: Phone) {
  await press(from, 'End call');
  for (const phone of [from, to]) await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible();
}
async function heardSoon(from: Phone, to: Phone, what: string) {
  const started = Date.now();
  await expect.poll(async () => {
    const [, b] = await traffic([from, to], 3);
    console.log(`${what} (${Date.now() - started} ms): other gets ${b.packetsIn} packets/s (${b.in} kbit/s)`);
    return b.packetsIn;
  }, { timeout: 15_000, intervals: [0] }).toBeGreaterThan(SOUND);
}
async function heard(from: Phone, to: Phone, yes: boolean, what: string, seconds = 6) {
  const [a, b] = await traffic([from, to], seconds);
  console.log(`${what}: sends ${a.packetsOut} packets/s (${a.out} kbit/s), the other gets ${b.packetsIn} packets/s (${b.in} kbit/s)`);
  if (yes) { expect(a.packetsOut).toBeGreaterThan(SOUND); expect(b.packetsIn).toBeGreaterThan(SOUND); }
  else { expect(a.packetsOut).toBeLessThan(SOUND); expect(b.packetsIn).toBeLessThan(SOUND); }
}

let before: Record<string, unknown> = {};
test.beforeAll(({ phones: { alice, bob } }) => {
  before = { alice: crashes(alice), bob: crashes(bob) };
  for (const phone of [alice, bob]) adb(phone, 'shell', 'run-as chat.haydn.app touch files/sound-always');
});
test.beforeEach(async ({ phones: { alice, bob } }) => {
  await openTab(alice, 'Chats'); await openTab(bob, 'Chats');
  await openChat(alice, 'Bob'); await openChat(bob, 'Alice');
});
test.afterAll(({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) adb(phone, 'shell', 'run-as chat.haydn.app rm -f files/sound-always');
  expect({ alice: crashes(alice), bob: crashes(bob) }).toEqual(before);
});

test('a muted phone sends no sound, and is heard at once after unmuting', async ({ phones: { alice, bob } }) => {
  test.setTimeout(6 * 60_000);
  await call(alice, bob);
  await press(bob, MUTE);
  await wait(3);
  await heard(alice, bob, true, 'unmuted', 20);
  await press(alice, MUTE);
  await wait(2);
  await heard(alice, bob, false, 'muted', 20);
  for (const pause of [5, 60]) {
    await press(alice, UNMUTE);
    await heardSoon(alice, bob, 'unmuted again');
    await heard(alice, bob, true, 'unmuted again steady', 20);
    await press(alice, MUTE);
    await wait(pause);
    await heard(alice, bob, false, `muted for ${pause} s`, 5);
  }
  // Ten quick taps end where they began, eleven don't.
  for (let i = 0; i < 10; i++) await press(alice, i % 2 ? MUTE : UNMUTE);
  await expect(alice.screen.getByLabel(UNMUTE)).toBeVisible();
  await heard(alice, bob, false, 'after ten quick taps');
  await press(alice, UNMUTE);
  await heardSoon(alice, bob, 'and one more');
  await heard(alice, bob, true, 'and one more steady', 20);
  await press(alice, MUTE);
  await hangUp(alice, bob);
  // The next call begins with the microphone on.
  await call(alice, bob);
  await expect(alice.screen.getByLabel(MUTE)).toBeVisible();
  await press(bob, MUTE);
  await wait(3);
  await heard(alice, bob, true, 'the next call', 20);
  await hangUp(alice, bob);
});

test('muting stays while the phone is locked, and ends when the button says so', async ({ phones: { alice, bob } }) => {
  test.setTimeout(5 * 60_000);
  await call(alice, bob);
  await press(bob, MUTE);
  await press(alice, MUTE);
  lock(alice);
  await wait(60);
  // Locked phones poll during a call, at far fewer packets/s than active sound.
  await heard(alice, bob, false, 'locked and muted', 10);
  await unlock(alice);
  await press(alice, UNMUTE);
  await heardSoon(alice, bob, 'unlocked and unmuted');
  await heard(alice, bob, true, 'unlocked and unmuted steady', 20);
  await hangUp(alice, bob);
});

test('the picture goes on while the sound is off', async ({ phones: { alice, bob } }) => {
  test.setTimeout(4 * 60_000);
  await call(alice, bob, 'Video');
  await press(bob, 'Turn video off');
  await press(bob, MUTE);
  await wait(5);
  const [on] = await traffic([alice], 15);
  await press(alice, MUTE);
  await wait(2);
  const [off] = await traffic([alice], 15);
  await press(alice, UNMUTE);
  await wait(2);
  const [again] = await traffic([alice], 15);
  console.log(`camera on: ${on.out} kbit/s, muted ${off.out}, unmuted again ${again.out}; packets/s ${on.packetsOut}, ${off.packetsOut}, ${again.packetsOut}`);
  expect(off.out).toBeGreaterThan(60);
  await press(alice, 'Turn video off');
  await wait(3);
  await heard(alice, bob, true, 'camera off, sound on', 20);
  await hangUp(alice, bob);
});

test('a muted phone sends no sound in a voice channel', async ({ phones: { alice, bob } }) => {
  test.setTimeout(4 * 60_000);
  for (const phone of [alice, bob]) await joinVoice(phone);
  await expect(text(alice, 'Muted')).toHaveCount(2, { timeout: 30_000 });
  await wait(5);
  await heard(alice, bob, false, 'both muted', 20);
  await press(alice, 'Unmute');
  await heard(alice, bob, true, 'one speaks', 20);
  await press(alice, 'Mute');
  await wait(2);
  await heard(alice, bob, false, 'muted again');
  for (const phone of [alice, bob]) await press(phone, 'Leave voice channel');
});
