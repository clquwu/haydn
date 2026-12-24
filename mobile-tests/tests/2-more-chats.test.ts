import { randomBytes } from 'node:crypto';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, arrivesBelow, fill, openChat, openTab, pushFixture, pushFile, send, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-4);

test.beforeEach(async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
});

/** The phone's own photo picker, which shows the newest first. */
async function pickNewest(phone: Phone) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Attach photo or file').tap();
  await text(phone, 'Photo').tap();
  await text(phone, /^(Photo|GIF|Animated).* taken on/i).first().tap();
}

test('a GIF from the phone moves, and a photo that is only called .gif is a photo', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  for (const [name, target, label] of [['moving.gif', 'moving', 'Animated GIF'], ['camera.jpg', 'still', 'Photo']]) {
    await send(alice, `Then ${target} ${tag}`);
    await expect(text(bob, `Then ${target} ${tag}`)).toBeVisible();
    pushFixture(alice, name, `/sdcard/Pictures/${target}-${tag}.gif`);
    await pickNewest(alice);
    await expect(text(alice, /^Send (GIF|photo)\?$/)).toBeVisible();
    await text(alice, 'Send').last().tap();
    await arrivesBelow(bob, bob.screen.getByLabel(label, { exact: true }), `Then ${target} ${tag}`);
  }
});

test('text that is not sent stays with its chat', async ({ phones: { alice } }) => {
  await fill(alice.screen.getByRole('textfield').last(), `Later ${tag}`);
  await openTab(alice, 'You');
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await expect(text(alice, `Later ${tag}`)).toBeVisible();
  await send(alice, `Now ${tag}`);
});

test('an app that Android ended opens the same chat or the list, and nothing is lost', async ({ phones: { alice, bob } }) => {
  await send(alice, `Before the end ${tag}`);
  await expect(text(bob, `Before the end ${tag}`)).toBeVisible();
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await new Promise((done) => setTimeout(done, 3_000));
  const process = () => adb(bob, 'shell', `pidof ${APP} || true`).trim();
  const old = process();
  // As Android does when it needs memory: the screen's state stays, the process goes.
  adb(bob, 'shell', `run-as ${APP} kill -9 ${old}`);
  await expect.poll(process).not.toBe(old);
  adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  await expect(bob.screen.getByLabel('Attach photo or file').or(bob.screen.getByLabel('New chat')).first()).toBeVisible();
  await openChat(bob, 'Alice');
  await expect(text(bob, `Before the end ${tag}`)).toBeVisible();
});

test('a photo over 7 MB still arrives, made smaller', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  await send(alice, `Large one ${tag}`);
  await expect(text(bob, `Large one ${tag}`)).toBeVisible();
  // Noise can't be compressed: 1700 × 1700 points of it are about 8.7 MB.
  const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
  try {
    const file = join(folder, 'large.png');
    writeFileSync(file, noisyPng(1700));
    pushFile(alice, file, `/sdcard/Pictures/large-${tag}.png`);
  } finally {
    rmSync(folder, { recursive: true });
  }
  await pickNewest(alice);
  await expect(text(alice, 'Send photo?')).toBeVisible();
  await text(alice, 'Send').last().tap();
  await arrivesBelow(bob, bob.screen.getByLabel('Photo', { exact: true }), `Large one ${tag}`, 60_000);
});

test('a chat shows the time of the zone the phone is in', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  const zone = adb(alice, 'shell', 'getprop persist.sys.timezone').trim();
  const auto = adb(alice, 'shell', 'settings get global auto_time_zone').trim();
  await send(alice, `What time ${tag}`);
  await expect(text(bob, `What time ${tag}`)).toBeVisible();
  const at = Number(adb(alice, 'shell', 'date +%s')) * 1_000;
  const shown = (timeZone: string, minutes: number) =>
    new Intl.DateTimeFormat('en-GB', { timeZone, hour: '2-digit', minute: '2-digit' }).format(at + minutes * 60_000);
  try {
    adb(alice, 'shell', 'settings put global auto_time_zone 0');
    for (const next of ['Asia/Tokyo', 'America/New_York']) {
      adb(alice, 'shell', `cmd alarm set-timezone ${next}`);
      await expect(text(alice, new RegExp(`${shown(next, 0)}|${shown(next, -1)}`)).last()).toBeVisible({ timeout: 65_000 });
    }
  } finally {
    adb(alice, 'shell', `cmd alarm set-timezone ${zone}`);
    adb(alice, 'shell', `settings put global auto_time_zone ${auto}`);
  }
});

/** A picture that can't be made smaller without changing it. */
function noisyPng(size: number) {
  const { crc32, deflateSync } = require('node:zlib') as typeof import('node:zlib');
  const chunk = (type: string, data: Buffer) => {
    const body = Buffer.concat([Buffer.from(type, 'latin1'), data]);
    const [length, check] = [Buffer.alloc(4), Buffer.alloc(4)];
    length.writeUInt32BE(data.length);
    check.writeUInt32BE(crc32(body));
    return Buffer.concat([length, body, check]);
  };
  const head = Buffer.alloc(13);
  head.writeUInt32BE(size, 0);
  head.writeUInt32BE(size, 4);
  head.set([8, 2, 0, 0, 0], 8);
  const rows = randomBytes(size * (size * 3 + 1));
  for (let row = 0; row < size; row++) rows[row * (size * 3 + 1)] = 0;
  return Buffer.concat([Buffer.from('89504e470d0a1a0a', 'hex'), chunk('IHDR', head), chunk('IDAT', deflateSync(rows)), chunk('IEND', Buffer.alloc(0))]);
}
