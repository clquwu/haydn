import { execFileSync } from 'node:child_process';
import { expect, serial, type Phone } from './phones';
import { adb, openTab, pushFixture, tapNewestPhoto, text } from './haydn';

/** How much of the space left of [name] has the colors of photo.png, which has the same blue everywhere. */
async function showsPhoto(phone: Phone, name: ReturnType<typeof text>) {
  const box = (await name.boundingBox())!;
  const raw = execFileSync('adb', ['-s', serial(phone), 'exec-out', 'screencap'], { maxBuffer: 64 * 1024 * 1024, timeout: 20_000 });
  const width = raw.readUInt32LE(0);
  const dp = Number(adb(phone, 'shell', 'wm density').match(/(\d+)\s*$/)![1]) / 160;
  let [alike, all] = [0, 0];
  for (let y = Math.round(box.y); y < box.y + 24 * dp; y += 3) {
    for (let x = Math.max(0, Math.round(box.x - 50 * dp)); x < box.x - 14 * dp; x += 3) {
      const [r, g, b] = raw.subarray(16 + (y * width + x) * 4);
      all++;
      if (Math.abs(b - 140) < 20 && Math.abs(r - b) + Math.abs(g - b) > 40) alike++;
    }
  }
  return alike / all;
}

/** Whether the picture of `choosePicture` is left of `name`. */
export const expectPhoto = (phone: Phone, name: () => ReturnType<typeof text> | Promise<ReturnType<typeof text>>, there: boolean) => {
  const poll = expect.poll(async () => showsPhoto(phone, await name()), { timeout: 45_000 });
  return there ? poll.toBeGreaterThan(0.25) : poll.toBeLessThan(0.05);
};

/** The lowest of these on the screen, which is the newest in a chat or channel. The order in which they are found says nothing. */
export async function lowest(phone: Phone, value: string) {
  const all = text(phone, value);
  const boxes = await Promise.all(Array.from({ length: await all.count() }, (_, i) => all.nth(i).boundingBox().catch(() => null)));
  return all.nth(boxes.reduce((best, box, i) => (box && box.y > (boxes[best]?.y ?? -1) ? i : best), 0));
}

export async function openPictures(phone: Phone) {
  await openTab(phone, 'You');
  await text(phone, 'Profile picture').first().tap();
  await expect(text(phone, /Everybody you chat with gets it/)).toBeVisible();
}

export async function choosePicture(phone: Phone) {
  pushFixture(phone, 'photo.png', '/sdcard/Pictures/haydn-me.png');
  await openPictures(phone);
  await text(phone, /^(Choose a|Change) picture$/).tap();
  await tapNewestPhoto(phone, 'haydn-me.png');
  await expect(text(phone, 'Picture saved.')).toBeVisible();
  await phone.screen.getByLabel('Close settings').tap();
}
