import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, openChat, pushFile, send, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts, and ten photos many1.jpg to many10.jpg in the folder HAYDN_MANY.
// How a chat full of photos scrolls, for example on an old Android with little memory.
const tag = Date.now().toString(36).slice(-4);
const folder = process.env.HAYDN_MANY;
const loaded = (phone: Phone) => phone.screen.getByLabel('Photo', { exact: true });
const wait = (ms: number) => new Promise((done) => setTimeout(done, ms));
const memory = (phone: Phone) => Number(adb(phone, 'shell', `dumpsys meminfo ${APP} | grep -m1 TOTAL`).trim().split(/\s+/)[1]);

// Beside the photos: on a slow phone Android takes some of these for a tap, which would open one.
function scroll(phone: Phone, down: boolean) {
  const [from, to] = down ? [1700, 600] : [600, 1700];
  adb(phone, 'shell', `input swipe 1060 ${from} 1060 ${to} 180`);
}

function frames(phone: Phone) {
  const said = adb(phone, 'shell', `dumpsys gfxinfo ${APP}`);
  const read = (name: string) => said.match(new RegExp(`${name}: (.*)`))?.[1];
  return ['Total frames rendered', 'Janky frames', '50th percentile', '90th percentile', '95th percentile', '99th percentile'].map((name) => `${name}: ${read(name)}`).join(', ');
}

test('a chat with 21 photos scrolls', async ({ phones: { alice, bob } }) => {
  test.skip(!folder, 'HAYDN_MANY says where the photos are');
  test.setTimeout(900_000);
  for (const phone of [alice, bob]) await phone.launchApp(APP);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  // Three at a time from the uppermost row: further down, the picker has its button on top of the photos.
  for (let round = 0; round < 7; round++) {
    for (let n = 0; n < 3; n++) pushFile(bob, join(folder!, `many${(round * 3 + n) % 10 + 1}.jpg`), `/sdcard/Pictures/many-${tag}-${round}-${n}.jpg`);
    await bob.screen.keyboard.hide();
    await bob.screen.getByLabel('Attach photo or file').tap();
    await text(bob, 'Photo').tap();
    const newest = text(bob, /^((Photo|GIF|Animated).* taken on|many-)/i);
    await expect(newest.first()).toBeVisible();
    await wait(1_000);
    const boxes = [];
    for (let n = 0; n < await newest.count(); n++) boxes.push(await newest.nth(n).boundingBox().catch(() => null));
    const first = boxes.filter((box) => box !== null).sort((a, b) => a.y - b.y || a.x - b.x).slice(0, 3);
    for (const box of first) { await bob.screen.tap(box.x + box.width / 2, box.y + box.height / 2); await wait(300); }
    await text(bob, /^(Add|Done|Select)( \(\d+\))?$/i).tap();
    await expect(bob.screen.getByLabel('Photo 3 of 3')).toBeVisible({ timeout: 60_000 });
    await bob.screen.getByLabel('Send message').tap();
    await expect(bob.screen.getByLabel('Photo 1 of 3')).not.toBeVisible({ timeout: 120_000 });
    await send(bob, `Sent ${round} ${tag}`);
    await expect(text(alice, `Sent ${round} ${tag}`)).toBeVisible({ timeout: 120_000 });
  }
  await wait(5_000);
  console.log(`memory before ${memory(alice)} KB`);
  // Upwards everything still has to load, afterwards it comes from the phone itself.
  for (const what of ['up, first time', 'down', 'up, second time', 'down again']) {
    adb(alice, 'shell', `dumpsys gfxinfo ${APP} reset`);
    for (let i = 0; i < 14; i++) { scroll(alice, what.startsWith('down')); await wait(500); }
    console.log(`${what}: ${frames(alice)}, memory ${memory(alice)} KB`);
  }
  for (let i = 0; i < 6; i++) { scroll(alice, false); await wait(1500); }
  // The swipes can end at the start of the chat, above all photos.
  for (let i = 0; i < 10 && !(await loaded(alice).first().isVisible()); i++) { scroll(alice, true); await wait(1500); }
  await expect(loaded(alice).first()).toBeVisible({ timeout: 60_000 });
  expect(adb(alice, 'shell', `pidof ${APP}`).trim()).not.toBe('');
});
