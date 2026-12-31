import { execFileSync } from 'node:child_process';
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { APP, expect, serial, test, type Phone } from './support/phones';
import { adb, openChat, pushFile, pushFixture, send, sendNewestPhoto, text } from './support/haydn';

// For Android 9, where the emulator's slow network is as quick as ever: how a photo looks when only its first part is there,
// and choosing several photos in the old file list. Needs the chat between Alice and Bob from 1-chat.test.ts, and HAYDN_MANY.
const tag = Date.now().toString(36).slice(-4);
const many = process.env.HAYDN_MANY;
const wait = (ms: number) => new Promise((done) => setTimeout(done, ms));
function shot(phone: Phone, name: string) {
  if (process.env.HAYDN_SHOTS) writeFileSync(join(process.env.HAYDN_SHOTS, `more-${name}.png`), execFileSync('adb', ['-s', serial(phone), 'exec-out', 'screencap', '-p'], { maxBuffer: 64 * 1024 * 1024 }));
}

test.beforeEach(async ({ phones: { alice, bob } }) => {
  test.skip(!many, 'needs photos');
  for (const phone of [alice, bob]) await phone.launchApp(APP);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
});

test('on mobile data a photo is blurry until somebody taps it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  adb(alice, 'shell', 'svc wifi disable');
  try {
    await wait(10_000);
    await send(bob, `Mobile ${tag}`);
    await expect(text(alice, `Mobile ${tag}`)).toBeVisible({ timeout: 90_000 });
    pushFile(bob, join(many!, 'many4.jpg'), `/sdcard/Pictures/mobile-${tag}.jpg`);
    await bob.screen.keyboard.hide();
    await bob.screen.getByLabel('Attach photo or file').tap();
    await text(bob, 'Photo').tap();
    await sendNewestPhoto(bob, `mobile-${tag}.jpg`);
    await expect(text(alice, 'Tap to load in full').last()).toBeVisible({ timeout: 60_000 });
    shot(alice, 'mobile-first-part');
    await text(alice, 'Tap to load in full').last().tap();
    await wait(6_000);
    shot(alice, 'mobile-open');
    adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
    await expect(text(alice, 'Tap to load in full')).not.toBeVisible({ timeout: 30_000 });
    shot(alice, 'mobile-whole');
  } finally {
    adb(alice, 'shell', 'svc wifi enable');
    await wait(10_000);
  }
});

test('several photos can be chosen in the old file list', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await send(alice, `Several ${tag}`);
  await expect(text(bob, `Several ${tag}`)).toBeVisible({ timeout: 60_000 });
  for (const n of [1, 2, 3]) pushFixture(alice, 'photo.png', `/sdcard/Pictures/several${n}-${tag}.png`);
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  for (const n of [1, 2, 3]) {
    const box = (await text(alice, new RegExp(`several${n}-${tag}`)).first().boundingBox())!;
    const [x, y] = [box.x + box.width / 2, box.y + box.height / 2].map(Math.round);
    // Only the first one has to be held.
    adb(alice, 'shell', `input swipe ${x} ${y} ${x} ${y} ${n === 1 ? 1200 : 60}`);
    await wait(700);
  }
  shot(alice, 'several-chosen');
  // "Done" belongs to the arrow that goes back.
  await text(alice, /^Open$/i).first().tap();
  await wait(4_000);
  shot(alice, 'several-ready');
  await expect(alice.screen.getByLabel('Photo 3 of 3')).toBeVisible();
  await alice.screen.getByLabel('Send message').tap();
  await expect(alice.screen.getByLabel('Photo 1 of 3')).not.toBeVisible({ timeout: 40_000 });
  await wait(5_000);
  shot(bob, 'several-arrived');
});
