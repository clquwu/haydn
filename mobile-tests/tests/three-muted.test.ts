import { expect, type Phone } from './support/phones';
import { talks } from './support/calls';
import { adb, createAccount, fill, openChat, openTab, send, text } from './support/haydn';
import { crashes, traffic, wait } from './support/sound';
import { befriend, startOver, test } from './support/three';

/* A muted phone sends no sound in a call of three, and everybody who is in the call then hears it after unmuting. */
startOver();
const MUTE = 'Mute microphone', UNMUTE = 'Unmute microphone', SOUND = 25;
const press = (phone: Phone, label: string) => phone.screen.getByLabel(label).tap();

test.afterAll(({ phones: { alice, bob }, carol }) => {
  for (const phone of [alice, bob, carol]) {
    adb(phone, 'shell', 'run-as chat.haydn.app rm -f files/sound-always');
    adb(phone, 'shell', 'run-as chat.haydn.app touch files/records-soon');
  }
});

test('muting in a group call, while others join and leave', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(12 * 60_000);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  await befriend(alice, carol, 'Carol');
  await openTab(alice, 'Chats');
  await press(alice, 'New chat');
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), 'Quiet three');
  await alice.screen.keyboard.hide();
  for (const name of ['Bob', 'Carol']) await text(alice, name).last().tap();
  await text(alice, 'Create group').last().tap();
  for (const phone of [bob, carol]) {
    const began = Date.now();
    await expect(text(phone, 'Quiet three').first()).toBeVisible({ timeout: 90_000 });
    console.log(`Quiet three visible after ${Date.now() - began} ms`);
    await text(phone, 'Quiet three').first().tap();
  }
  await send(bob, 'Bob is there');
  await expect(text(carol, 'Bob is there')).toBeVisible({ timeout: 90_000 });
  // Prevent backup uploads from firing mid-call and keep silent emulator Opus sending packets when unmuted.
  for (const phone of [alice, bob, carol]) {
    adb(phone, 'shell', 'run-as chat.haydn.app rm -f files/records-soon');
    adb(phone, 'shell', 'run-as chat.haydn.app touch files/sound-always');
  }
  const before = [alice, bob, carol].map((phone) => crashes(phone));

  // Alice begins, Bob answers and mutes. Carol answers only after that.
  await press(alice, 'Audio call');
  await press(bob, 'Answer with audio');
  await talks(bob);
  await press(bob, MUTE);
  await press(carol, 'Answer with audio');
  for (const phone of [alice, bob, carol]) await talks(phone);
  await press(alice, MUTE);
  await press(carol, MUTE);
  await wait(5);
  const all = [alice, bob, carol], names = ['Alice', 'Bob', 'Carol'];
  const say = (what: string, rates: Awaited<ReturnType<typeof traffic>>, who = names) =>
    console.log(`${what}: ${rates.map((rate, i) => `${who[i]} out ${rate.packetsOut} packets/s (${rate.out} kbit/s) in ${rate.packetsIn} packets/s (${rate.in} kbit/s)`).join(', ')}`);
  const quiet = await traffic(all);
  say('all muted', quiet);
  for (const rate of quiet) expect(rate.packetsOut).toBeLessThan(SOUND);
  for (let i = 0; i < 3; i++) {
    await press(all[i], UNMUTE);
    const rates = await traffic(all, 8);
    say(`${names[i]} speaks`, rates);
    // One stream for each of the two others.
    expect(rates[i].packetsOut).toBeGreaterThan(2 * SOUND);
    for (let j = 0; j < 3; j++) if (j !== i) expect(rates[j].packetsIn).toBeGreaterThan(SOUND);
    await press(all[i], MUTE);
    await wait(2);
  }

  // The one who was in first leaves, while the other two are muted.
  await press(alice, 'End call');
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
  await wait(5);
  for (const [from, to, name] of [[bob, carol, 'Bob'], [carol, bob, 'Carol']] as const) {
    await press(from, UNMUTE);
    const rates = await traffic([from, to], 8);
    say(`${name} speaks after Alice left`, rates, [name, 'the other']);
    expect(rates[0].packetsOut).toBeGreaterThan(SOUND);
    expect(rates[1].packetsIn).toBeGreaterThan(SOUND);
    await press(from, MUTE);
    await wait(2);
  }
  await press(bob, 'End call');
  if (await carol.screen.getByLabel('End call').isVisible()) await carol.screen.getByLabel('End call').tap({ timeout: 2_000 }).catch(() => {});
  expect([alice, bob, carol].map((phone) => crashes(phone))).toEqual(before);
});

test('a call that comes in during a muted one leaves it muted', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(5 * 60_000);
  for (const [phone, name] of [[alice, 'Bob'], [bob, 'Alice'], [carol, 'Alice']] as const) {
    await openTab(phone, 'Chats');
    await openChat(phone, name);
  }
  await press(alice, 'Audio call');
  await press(bob, 'Answer with audio');
  await talks(alice);
  await press(alice, MUTE);
  await press(bob, MUTE);
  await press(carol, 'Audio call');
  await wait(8);
  const second = alice.screen.getByLabel('Decline call');
  const shown = await second.isVisible();
  console.log(`the second call ${shown ? 'was shown and declined' : 'was not shown over the first one'}`);
  if (shown) await second.tap();
  else if (await carol.screen.getByLabel('End call').isVisible()) await press(carol, 'End call');
  await expect(alice.screen.getByLabel(UNMUTE)).toBeVisible();
  await wait(4);
  const [quiet] = await traffic([alice], 8);
  expect(quiet.packetsOut).toBeLessThan(SOUND);
  await press(alice, UNMUTE);
  const [a, b] = await traffic([alice, bob], 8);
  console.log(`muted ${quiet.packetsOut} packets/s (${quiet.out} kbit/s), unmuted ${a.packetsOut} packets/s (${a.out} kbit/s), Bob gets ${b.packetsIn} packets/s (${b.in} kbit/s)`);
  expect(a.packetsOut).toBeGreaterThan(SOUND);
  expect(b.packetsIn).toBeGreaterThan(SOUND);
  await press(alice, 'End call');
});
