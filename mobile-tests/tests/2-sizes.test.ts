import { execFileSync } from 'node:child_process';
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { APP, expect, serial, test, type Phone } from './support/phones';
import { adb, openChat, openTab, send, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts. With HAYDN_PICTURES it also takes pictures for somebody to look at.
const folder = process.env.HAYDN_PICTURES ?? '';
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
async function shoot(phone: Phone, name: string) {
  await wait(1.5);
  if (!folder) return;
  mkdirSync(folder, { recursive: true });
  writeFileSync(join(folder, `${name}.png`), execFileSync('adb', ['-s', serial(phone), 'exec-out', 'screencap', '-p'], { maxBuffer: 64 * 1024 * 1024 }));
}
const normal = (phone: Phone) => adb(phone, 'shell', 'settings put system font_scale 1.0; wm size reset; wm density reset');
test.afterAll(({ phones: { alice, bob } }) => { normal(alice); normal(bob); });

for (const [name, change] of [
  ['large-text', 'settings put system font_scale 2.0'],
  ['small-phone', 'wm size 720x1280; wm density 320'],
  ['tablet', 'wm size 1600x2560; wm density 320'],
  ['tablet-sideways', 'wm size 2560x1600; wm density 320'],
] as const) test(`chats and calls work with ${name.replace('-', ' ')}`, async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  const tag = `${name} ${Date.now().toString(36).slice(-4)}`;
  try {
    adb(alice, 'shell', 'am', 'force-stop', APP);
    adb(alice, 'shell', change);
    await wait(4);
    await alice.launchApp(APP);
    await openTab(alice, 'Chats');
    await shoot(alice, `${name}-chats`);
    await openChat(alice, 'Bob');
    await openTab(bob, 'Chats');
    await openChat(bob, 'Alice');
    await send(alice, tag);
    await expect(text(bob, tag)).toBeVisible();
    for (const phone of [alice, bob]) await phone.screen.keyboard.hide();
    await shoot(alice, `${name}-chat`);
    await bob.screen.getByLabel('Video call').tap();
    await expect(alice.screen.getByLabel('Answer with video')).toBeVisible();
    await shoot(alice, `${name}-ringing`);
    await alice.screen.getByLabel('Answer with video').tap();
    await expect(text(alice, /^\d\d:\d\d$/)).toBeVisible({ timeout: 45_000 });
    await shoot(alice, `${name}-call`);
    await alice.screen.getByLabel('End call').tap();
    await expect(bob.screen.getByLabel('End call')).not.toBeVisible();
    await openTab(alice, 'Spaces');
    await shoot(alice, `${name}-spaces`);
    await openTab(alice, 'You');
    await expect(text(alice, 'My card')).toBeVisible();
  } finally {
    normal(alice);
    await wait(3);
  }
});
