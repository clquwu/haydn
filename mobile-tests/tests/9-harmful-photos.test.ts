import { execFileSync } from 'node:child_process';
import { readdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { APP, expect, serial, test, type Phone } from './support/phones';
import { adb, openChat, pushFixture, send, sendNewestPhoto, text } from './support/haydn';

// What an attacker with a changed app could send. Bob's app must be the one that sends files/harmful instead of a photo.
// HAYDN_HARMFUL is a folder with those files. Needs the chat between Alice and Bob from 1-chat.test.ts.
const folder = process.env.HAYDN_HARMFUL;
const tag = Date.now().toString(36).slice(-4);
const wait = (ms: number) => new Promise((done) => setTimeout(done, ms));
const pid = (phone: Phone) => adb(phone, 'shell', `pidof ${APP}`).trim();
const most = (phone: Phone) => Number(adb(phone, 'shell', `run-as ${APP} cat /proc/${pid(phone)}/status`).match(/VmHWM:\s+(\d+)/)?.[1] ?? 0);
function shot(phone: Phone, name: string) {
  if (process.env.HAYDN_SHOTS) writeFileSync(join(process.env.HAYDN_SHOTS, `harm-${name}.png`), execFileSync('adb', ['-s', serial(phone), 'exec-out', 'screencap', '-p'], { maxBuffer: 64 * 1024 * 1024 }));
}

for (const file of folder ? readdirSync(folder).sort() : []) {
  test(`does no harm: ${file}`, async ({ phones: { alice, bob } }) => {
    test.setTimeout(180_000);
    for (const phone of [alice, bob]) await phone.launchApp(APP);
    await openChat(bob, 'Alice');
    await openChat(alice, 'Bob');
    const line = `Harm ${file.replace(/\W/g, ' ')} ${tag}`;
    await send(bob, line);
    await expect(text(alice, line)).toBeVisible();
    pushFixture(bob, 'photo.png', `/sdcard/Pictures/harm-${Date.now()}.png`);
    adb(bob, 'push', join(folder!, file), '/data/local/tmp/harmful');
    adb(bob, 'shell', `chmod 644 /data/local/tmp/harmful; run-as ${APP} sh -c 'cp /data/local/tmp/harmful files/harmful; echo ${file.split('.').pop()} > files/harmful-kind'`);
    await bob.screen.keyboard.hide();
    await bob.screen.getByLabel('Attach photo or file').tap();
    await text(bob, 'Photo').tap();
    const before = pid(alice);
    await sendNewestPhoto(bob);
    // The changed app deletes it when it takes it.
    await expect.poll(() => adb(bob, 'shell', `run-as ${APP} ls files`), { timeout: 30_000 }).not.toMatch(/harmful\s/);
    await wait(7_000);
    shot(alice, `${file}-chat`);
    // Below the line there is the photo, or what stands for it.
    const top = (await text(alice, line).last().boundingBox())!.y;
    const places: string[] = [];
    for (const label of ['Photo', 'Loading photo', 'GIF', 'Retry photo']) {
      const found = label === 'Retry photo' ? text(alice, label) : alice.screen.getByLabel(label, { exact: true });
      for (let i = 0; i < await found.count(); i++) {
        const box = await found.nth(i).boundingBox().catch(() => null);
        if (!box || box.y <= top) continue;
        places.push(label);
        if (label !== 'Photo') continue;
        await alice.screen.tap(box.x + box.width / 2, box.y + Math.min(box.height, 200) / 2);
        await wait(4_000);
        shot(alice, `${file}-open`);
        adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
        break;
      }
    }
    console.log(`${file}: ${places.join(', ') || 'nothing known below the line'}; most memory so far: Android 9 ${most(alice)} kB, Android 16 ${most(bob)} kB`);
    expect(pid(alice)).toBe(before);
    await send(alice, `Still here ${file.replace(/\W/g, ' ')} ${tag}`);
    await expect(text(bob, `Still here ${file.replace(/\W/g, ' ')} ${tag}`)).toBeVisible();
  });
}
