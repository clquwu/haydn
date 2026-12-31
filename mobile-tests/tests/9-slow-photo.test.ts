import { execFileSync } from 'node:child_process';
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { APP, expect, serial, test, type Phone } from './support/phones';
import { adb, openChat, pushFile, send, sendNewestPhoto, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts. HAYDN_MANY has many4.jpg.
const tag = Date.now().toString(36).slice(-4);
const many = process.env.HAYDN_MANY;
const wait = (ms: number) => new Promise((done) => setTimeout(done, ms));
/** Only what is below this line: older photos are still on the screen. */
async function below(phone: Phone, label: string, line: string) {
  const top = (await text(phone, line).last().boundingBox().catch(() => null))?.y ?? 0;
  const found = phone.screen.getByLabel(label, { exact: true });
  for (let i = await found.count().catch(() => 0) - 1; i >= 0; i--) {
    const box = await found.nth(i).boundingBox().catch(() => null);
    if (box && box.y > top) return box;
  }
  return null;
}
function shot(phone: Phone, name: string) {
  if (process.env.HAYDN_SHOTS) writeFileSync(join(process.env.HAYDN_SHOTS, `slow-${name}.png`), execFileSync('adb', ['-s', serial(phone), 'exec-out', 'screencap', '-p'], { maxBuffer: 64 * 1024 * 1024 }));
}
async function sendFile(from: Phone, path: string, name: string) {
  pushFile(from, path, `/sdcard/Pictures/${name}`);
  await from.screen.keyboard.hide();
  await from.screen.getByLabel('Attach photo or file').tap();
  await text(from, 'Photo').tap();
  await sendNewestPhoto(from, name);
}

test.beforeEach(async ({ phones: { alice, bob } }) => {
  test.skip(!many, 'needs photos');
  for (const phone of [alice, bob]) await phone.launchApp(APP);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
});

test('a photo on a slow connection is blurry first, and then sharp', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  test.skip(Number(adb(alice, 'shell', 'getprop ro.build.version.sdk')) < 29, 'the emulator of Android 9 has no slow network, see 9-old-android');
  await send(bob, `Slowly ${tag}`);
  await expect(text(alice, `Slowly ${tag}`)).toBeVisible();
  await alice.screen.keyboard.hide();
  adb(alice, 'emu', 'network', 'speed', '1000:1000');
  try {
    await sendFile(bob, join(many!, 'many4.jpg'), `slow-${tag}.jpg`);
    const seen: string[] = [];
    const start = Date.now();
    for (let i = 0; i < 120; i++) {
      const [picture, loading] = [await below(alice, 'Photo', `Slowly ${tag}`), await below(alice, 'Loading photo', `Slowly ${tag}`)];
      const now = `${picture ? 'photo' : 'none'}${loading ? '+loading' : ''}`;
      if (seen[seen.length - 1]?.split(' ')[0] !== now) { seen.push(`${now} ${Date.now() - start}ms`); shot(alice, `${seen.length}-${now}`); }
      if (picture && !loading && seen.length > 1) break;
      await wait(100);
    }
    console.log(seen.join(', '));
    expect(seen.some((one) => one.startsWith('photo+loading'))).toBe(true);
    expect(seen[seen.length - 1]).toMatch(/^photo \d/);
  } finally {
    adb(alice, 'emu', 'network', 'speed', 'full');
  }
});
