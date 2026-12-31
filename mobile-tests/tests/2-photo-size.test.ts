import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { expect, test, type Phone } from './support/phones';
import { adb, arrivesBelow, openChat, pushFile, send, sendNewestPhoto, text } from './support/haydn';
import { noisyPng } from './support/noise';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-4);
const newest = (phone: Phone) => adb(phone, 'shell', 'ls -t /sdcard/Download | head -1').trim();

/** Width and height, from the part of a JPEG that begins the picture itself. */
function sizeOf(photo: Buffer): [number, number] {
  expect(photo.subarray(0, 2).toString('hex')).toBe('ffd8');
  for (let at = 2; at < photo.length; at += 2 + photo.readUInt16BE(at + 2)) {
    if ([0xc0, 0xc1, 0xc2].includes(photo[at + 1])) return [photo.readUInt16BE(at + 7), photo.readUInt16BE(at + 5)];
  }
  throw new Error('No size in this photo');
}

/** The newest one. The order in which the test tool finds them says nothing. */
async function lowest(photos: ReturnType<typeof text>) {
  const places = await Promise.all(Array.from({ length: await photos.count() }, async (_, i) => (await photos.nth(i).boundingBox().catch(() => null))?.y ?? -1));
  return photos.nth(places.indexOf(Math.max(...places)));
}

for (const [width, height, comes] of [[5000, 400, [4096, 328]], [3800, 500, [3800, 500]]] as const) {
  test(`a photo that is ${width} pixels wide arrives with ${comes[0]}`, async ({ phones: { alice, bob } }) => {
    test.setTimeout(180_000);
    await openChat(alice, 'Bob');
    await openChat(bob, 'Alice');
    const line = `This wide: ${width} ${tag}`;
    await send(alice, line);
    await expect(text(bob, line)).toBeVisible();
    const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
    const file = join(folder, 'wide.png');
    const png = noisyPng(width, height);
    try {
      writeFileSync(file, png);
      pushFile(alice, file, `/sdcard/Pictures/wide-${width}-${tag}.png`);
    } finally {
      rmSync(folder, { recursive: true });
    }
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Attach photo or file').tap();
    await text(alice, 'Photo').tap();
    await sendNewestPhoto(alice);
    const photos = bob.screen.getByLabel('Photo', { exact: true });
    await arrivesBelow(bob, photos, line, 60_000);

    const save = bob.screen.getByLabel('Save file');
    await expect.poll(async () => {
      if (!(await save.isVisible())) await (await lowest(photos)).longPress();
      return save.isVisible();
    }, { timeout: 15_000 }).toBe(true);
    const before = newest(bob);
    await save.tap();
    await text(bob, /^save$/i).tap();
    await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
    await expect.poll(() => newest(bob), { timeout: 20_000 }).not.toBe(before);
    const read = () => Buffer.from(adb(bob, 'shell', `base64 '/sdcard/Download/${newest(bob)}'`), 'base64');
    // Until all of it is written.
    await expect.poll(() => read().subarray(-2).toString('hex'), { timeout: 20_000 }).toBe('ffd9');
    const photo = read();
    console.log(`${png.length} bytes became ${photo.length}`);
    const [w, h] = sizeOf(photo);
    expect(w).toBe(comes[0]);
    expect(Math.abs(h - comes[1])).toBeLessThanOrEqual(1);
    expect(photo.length).toBeLessThan(png.length * 3 / 4);
  });
}
