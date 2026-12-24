import { execFileSync } from 'node:child_process';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, arrivesBelow, openActions, openChat, openTab, pushFile, send, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts, and python3.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const pid = (phone: Phone) => adb(phone, 'shell', `pidof ${APP}`).trim();
const folder = mkdtempSync(join(tmpdir(), 'haydn-heavy-'));

async function sendFile(phone: Phone, name: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Attach photo or file').tap();
  await text(phone, 'File').tap();
  await text(phone, name).first().tap();
  await text(phone, 'Send').last().tap();
}

test.beforeEach(async ({ phones: { alice, bob } }) => {
  for (const [phone, other] of [[alice, 'Bob'], [bob, 'Alice']] as const) { await openTab(phone, 'Chats'); await openChat(phone, other); await phone.screen.keyboard.hide(); }
});

test('GIFs of 4000 by 4000 pixels do not close the app', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  const gif = join(folder, 'huge.gif');
  execFileSync('python3', ['-I', join(__dirname, 'fixtures/huge-gif.py'), gif]);
  const running = [pid(alice), pid(bob)];
  for (let i = 1; i <= 3; i++) {
    const name = `huge${i}-${tag}.gif`;
    await send(alice, `Before GIF ${i} ${tag}`);
    pushFile(alice, gif, `/sdcard/Pictures/${name}`);
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Attach photo or file').tap();
    await text(alice, 'Photo').tap();
    await text(alice, /^(Photo|GIF|Animated).* taken on/i).first().tap();
    await expect(text(alice, 'Send GIF?')).toBeVisible();
    await text(alice, 'Send').last().tap();
    await arrivesBelow(bob, bob.screen.getByLabel('Animated GIF', { exact: true }), `Before GIF ${i} ${tag}`, 60_000);
  }
  await wait(5);
  for (let i = 0; i < 3; i++) for (const phone of [alice, bob]) await phone.screen.swipe(i % 2 ? 'up' : 'down');
  // Back down to the newest message.
  await openTab(bob, 'Chats');
  await send(alice, `After the GIFs ${tag}`);
  await openChat(bob, 'Alice');
  await expect(text(bob, `After the GIFs ${tag}`)).toBeVisible();
  expect([pid(alice), pid(bob)]).toEqual(running);
  adb(alice, 'shell', `rm /sdcard/Pictures/huge*-${tag}.gif`);
});

test('a large file is saved whole while the phone is turned', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const name = `large-${tag}.bin`;
  const path = join(folder, name);
  execFileSync('dd', ['if=/dev/urandom', `of=${path}`, 'bs=1048576', 'count=6'], { stdio: 'ignore' });
  pushFile(alice, path, `/sdcard/Download/${name}`);
  const sum = adb(alice, 'shell', `sha256sum /sdcard/Download/${name}`).split(' ')[0];
  await sendFile(alice, name);
  await expect(text(bob, name).last()).toBeVisible({ timeout: 90_000 });
  await openActions(bob, name);
  await bob.screen.getByLabel('Save file').tap();
  await text(bob, /^save$/i).tap();
  // Android's own picker makes an empty file and forgets to answer when it is turned right now.
  await expect(text(bob, /^save$/i)).not.toBeVisible();
  adb(bob, 'shell', 'settings put system accelerometer_rotation 0');
  try {
    for (const turned of [1, 0, 1, 0]) { adb(bob, 'shell', `settings put system user_rotation ${turned}`); await wait(1); }
    await expect.poll(() => adb(bob, 'shell', `sha256sum /sdcard/Download/${name} 2>/dev/null || true`).split(' ')[0], { timeout: 90_000 }).toBe(sum);
    // One file, not a second try next to it.
    expect(adb(bob, 'shell', `ls /sdcard/Download | grep -c large-${tag}`).trim()).toBe('1');
  } finally {
    adb(bob, 'shell', 'settings put system user_rotation 0');
    for (const phone of [alice, bob]) adb(phone, 'shell', `rm -f /sdcard/Download/large-${tag}*`);
  }
});
