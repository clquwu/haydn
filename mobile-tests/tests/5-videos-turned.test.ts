import { execFileSync } from 'node:child_process';
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { APP, expect, serial, test, type Phone } from './support/phones';
import { addressServer } from './support/address-server';
import { adb, fill, openChat, openTab, pushFile, sendChosen, tapNewestPhoto, text } from './support/haydn';
import { lowest } from './support/picture';

// Needs the chat between Alice and Bob from 1-chat.test.ts. HAYDN_VIDEOS is a folder with phone.mp4 (12 seconds, 1080p, turned, 24.9 MB),
// small.mp4 (6 seconds, 720p), long.mp4 (36 seconds, over 50 MB), five.mp4 (5 seconds, 10 MB), trimmed.mp4 (12 seconds, of which its edit list shows 3),
// hevc.mp4 (HEVC with 8 bits, 7 seconds, 720p, 2 MB) and hlg.mp4 (HEVC with 10 bits and HDR, 5 seconds, 1080p).
const folder = process.env.HAYDN_VIDEOS;
const tag = Date.now().toString(36).slice(-4);
test.describe.configure({ mode: 'default' });
test.skip(!folder, 'needs videos');

// Two emulators only find each other with it, and a large file goes straight from one to the other.
const PORT = 3492;
let address: Awaited<ReturnType<typeof addressServer>> | undefined;
test.beforeAll(async ({ phones: { bob, alice } }) => {
  if (!folder) return;
  address = await addressServer(PORT);
  for (const phone of [bob, alice]) adb(phone, 'shell', `run-as ${APP} sh -c 'echo 10.0.2.2:${PORT} > files/address-servers'`);
});
test.afterAll(async ({ phones: { bob, alice } }) => {
  if (!address) return;
  for (const phone of [bob, alice]) adb(phone, 'shell', `run-as ${APP} rm files/address-servers`);
  await address.stop();
});

/** The emulator with Android 9 has no part that writes H.264: Android's own one crashes, and then the original goes out. */
const cannotWrite = (phone: Phone) => Number(adb(phone, 'shell', 'getprop ro.build.version.sdk')) < 29;

async function choose(phone: Phone, name: string) {
  const file = `${tag}-${Date.now()}-${name}`;
  pushFile(phone, join(folder!, name), `/sdcard/Movies/${file}`);
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Attach photo or file').tap();
  await text(phone, 'Photo').tap();
  if (Number(adb(phone, 'shell', 'getprop ro.build.version.sdk')) < 33) await tapNewestPhoto(phone, file);
  else await text(phone, /^Video.* taken on/).first().tap();
  const add = text(phone, /^(Add|Done)( \(\d+\))?$/);
  await expect(text(phone, 'Original quality').or(add).first()).toBeVisible();
  if (await add.isVisible()) await add.tap();
  await expect(text(phone, /^Video 1 of 1, /)).toBeVisible();
}

async function send(phone: Phone) {
  await phone.screen.getByLabel('Send message').tap();
  // Only the first time.
  const place = text(phone, 'Send without its location?');
  if (await place.isVisible({ timeout: 2_000 }).catch(() => false)) await text(phone, 'Send').last().tap();
}

/** Opens the lowest one of this length, and looks whether it really runs. */
async function plays(phone: Phone, seconds: number, name?: string) {
  const video = (await (await lowest(phone, `Video, ${seconds} seconds`)).boundingBox())!;
  const buttons = phone.screen.getByLabel('Play video');
  await expect(buttons.first()).toBeVisible({ timeout: 20_000 });
  let button = -1;
  // The order in which they are found isn't the one on the screen.
  for (let i = 0; i < await buttons.count(); i++) {
    const box = await buttons.nth(i).boundingBox().catch(() => null);
    const middle = box ? box.y + box.height / 2 : -1;
    if (middle > video.y && middle < video.y + video.height) button = i;
  }
  expect(button).toBeGreaterThanOrEqual(0);
  await buttons.nth(button).tap();
  await expect(phone.screen.getByLabel('Pause video')).toBeVisible({ timeout: 20_000 });
  if (name) for (const n of [1, 2, 3]) shot(phone, `${name}-runs-${n}`);
  else await new Promise((done) => setTimeout(done, 1_500));
  // On a slow phone, a short video can be over by now.
  const pause = phone.screen.getByLabel('Pause video');
  if (await pause.isVisible()) await pause.tap({ timeout: 2_000 }).catch(() => {});
  await expect(phone.screen.getByLabel('Position in the video')).toBeVisible();
  // The length and the picture are only on the screen, not where this tool could read them.
  if (name) shot(phone, name);
  await phone.screen.getByLabel('Close video').tap();
  await expect(phone.screen.getByLabel('Close video')).not.toBeVisible();
}

/** Only the first few MB of somebody come unasked each day, so mostly a large video waits for a tap. */
async function gets(phone: Phone) {
  // Once it is here, a video has no line at all. Other files in the chat still have theirs.
  const line = text(phone, /^\d+\.\d MB · (Tap to get it|Getting it|Arrives when|Goes on tomorrow)/);
  const waits = text(phone, /^\d+\.\d MB · Tap to get it$/);
  await expect(waits).toBeVisible({ timeout: 30_000 }).then(() => waits.tap(), () => {});
  await expect(line).not.toBeVisible({ timeout: 120_000 });
}

/** Only if HAYDN_SHOTS names a folder. */
function shot(phone: Phone, name: string) {
  if (process.env.HAYDN_SHOTS) writeFileSync(join(process.env.HAYDN_SHOTS, `video-turned-${name}.png`), execFileSync('adb', ['-s', serial(phone), 'exec-out', 'screencap', '-p'], { maxBuffer: 64 * 1024 * 1024 }));
}

test('a video is made smaller, arrives with a picture and plays in the chat', async ({ phones: { bob, alice } }) => {
  test.setTimeout(300_000);
  for (const phone of [bob, alice]) await phone.launchApp(APP);
  await openChat(bob, 'Alice');
  await openChat(alice, 'Bob');
  await choose(bob, 'phone.mp4');
  await expect(text(bob, 'View once')).not.toBeVisible();
  await send(bob);
  if (!cannotWrite(bob)) await expect(text(bob, 'Making the video smaller…')).toBeVisible();
  for (const phone of [bob, alice]) await expect(text(phone, 'Video, 12 seconds').last()).toBeVisible({ timeout: 120_000 });
  if (cannotWrite(bob)) await gets(alice);
  await alice.screen.getByLabel('Play video').last().tap();
  await expect(alice.screen.getByLabel('Pause video')).toBeVisible();
  await alice.screen.getByLabel('Pause video').tap();
  await expect(alice.screen.getByLabel('Position in the video')).toBeVisible();
  // Turned, it is still there.
  adb(alice, 'shell', 'settings put system accelerometer_rotation 0; settings put system user_rotation 1');
  await expect(alice.screen.getByLabel('Position in the video')).toBeVisible();
  adb(alice, 'shell', 'settings put system user_rotation 0');
  await alice.screen.getByLabel('Close video').tap();
  await expect(alice.screen.getByLabel('Close video')).not.toBeVisible();
});

test('making it smaller can be stopped, and the original goes out as a large file', async ({ phones: { bob, alice } }) => {
  test.setTimeout(300_000);
  test.skip(cannotWrite(bob), 'cannot write H.264');
  await openChat(bob, 'Alice');
  await choose(bob, 'phone.mp4');
  await send(bob);
  await text(bob, 'Cancel').tap();
  await expect(text(bob, /^Video 1 of 1, /)).toBeVisible();
  // The original goes out as a large file.
  await text(bob, 'Original quality').tap();
  await send(bob);
  await expect(text(bob, 'Original quality')).not.toBeVisible({ timeout: 60_000 });
  await expect(text(bob, 'Video, 12 seconds').last()).toBeVisible();
  await openChat(alice, 'Bob');
  await gets(alice);
  await plays(alice, 12, 'h264');
});

test('a video over 50 MB shows its picture, waits for a tap and plays from its pieces', async ({ phones: { bob, alice } }) => {
  test.setTimeout(360_000);
  await openChat(bob, 'Alice');
  await openChat(alice, 'Bob');
  await choose(bob, 'long.mp4');
  await text(bob, 'Original quality').tap();
  await send(bob);
  const waits = text(alice, /^\d\d\.\d MB · Tap to get it$/);
  await expect(waits).toBeVisible({ timeout: 120_000 });
  for (const phone of [bob, alice]) await expect(text(phone, 'Video, 36 seconds').last()).toBeVisible();
  shot(alice, 'waits');
  await waits.tap();
  await expect(text(alice, /^\d\d\.\d MB · Getting it$/)).toBeVisible({ timeout: 30_000 });
  shot(alice, 'moves');
  await expect(text(alice, /^\d\d\.\d MB · (?!Tap to save$)/)).not.toBeVisible({ timeout: 180_000 });
  shot(alice, 'here');
  await plays(alice, 36);
});

test('a trimmed video is sent without what was cut off', async ({ phones: { bob, alice } }) => {
  test.setTimeout(180_000);
  test.skip(cannotWrite(bob), 'cannot write H.264');
  await openChat(bob, 'Alice');
  await openChat(alice, 'Bob');
  await choose(bob, 'trimmed.mp4');
  await send(bob);
  for (const phone of [bob, alice]) await expect(text(phone, 'Video, 3 seconds').last()).toBeVisible({ timeout: 120_000 });
});

test('a small video in HEVC goes as it is and plays', async ({ phones: { bob, alice } }) => {
  test.setTimeout(180_000);
  await openChat(bob, 'Alice');
  await openChat(alice, 'Bob');
  await choose(bob, 'hevc.mp4');
  await send(bob);
  for (const phone of [bob, alice]) await expect(text(phone, 'Video, 7 seconds').last()).toBeVisible({ timeout: 60_000 });
  await plays(alice, 7, 'hevc');
});

test('a large video plays in a group too', async ({ phones: { bob, alice } }) => {
  test.setTimeout(300_000);
  await openTab(bob, 'Chats');
  await bob.screen.getByLabel('New chat').tap();
  await text(bob, 'New group').first().tap();
  await fill(bob.screen.getByRole('textfield').first(), `Films ${tag}`);
  await bob.screen.keyboard.hide();
  await text(bob, 'Alice').last().tap();
  await text(bob, 'Create group').last().tap();
  await openTab(alice, 'Chats');
  await text(alice, `Films ${tag}`).first().tap({ timeout: 60_000 });
  // Alice has used up her room on the servers for today, and in a group everything goes over them.
  await choose(alice, 'five.mp4');
  await text(alice, 'Original quality').tap();
  await send(alice);
  await expect(text(bob, 'Video, 5 seconds')).toBeVisible({ timeout: 120_000 });
  await gets(bob);
  await plays(bob, 5);
});

test('a small video goes as it is, also to a note', async ({ phones: { bob } }) => {
  test.setTimeout(180_000);
  await openTab(bob, 'Chats');
  await bob.screen.getByLabel('New chat').tap();
  await text(bob, 'Note to self').tap();
  await choose(bob, 'small.mp4');
  await sendChosen(bob);
  await expect(text(bob, 'Video, 6 seconds').last()).toBeVisible({ timeout: 60_000 });
  await bob.screen.getByLabel('Play video').last().tap();
  await expect(bob.screen.getByLabel('Close video')).toBeVisible();
  await expect(bob.screen.getByLabel('Play video').or(bob.screen.getByLabel('Pause video')).last()).toBeVisible();
  adb(bob, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(bob.screen.getByLabel('Close video')).not.toBeVisible();
});

// An emulator can't open HEVC with 10 bits, so it stands for a phone that can't read a video. Haydn could not take the location
// out of it, so it isn't sent. The reason is a short note of Android's own, which this tool can't read: look at the pictures.
// Whether HDR and HEVC are written well can only be seen on a real phone.
test('a video that this phone cannot open is not sent, with the reason', async ({ phones: { bob, alice } }) => {
  test.setTimeout(120_000);
  await openChat(bob, 'Alice');
  await openChat(alice, 'Bob');
  pushFile(bob, join(folder!, 'hlg.mp4'), `/sdcard/Movies/${tag}-hlg.mp4`);
  await bob.screen.keyboard.hide();
  await bob.screen.getByLabel('Attach photo or file').tap();
  await text(bob, 'Photo').tap();
  await text(bob, /^Video.* taken on/).first().tap();
  const add = text(bob, /^(Add|Done)( \(\d+\))?$/);
  await expect(add).toBeVisible();
  await add.tap();
  for (let i = 1; i <= 5; i++) {
    await new Promise((done) => setTimeout(done, 400));
    shot(bob, `refused-${i}`);
  }
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
  await expect(text(bob, /^Video 1 of 1, /)).not.toBeVisible();
  await expect(text(bob, 'Original quality')).not.toBeVisible();
  for (const phone of [bob, alice]) await expect(text(phone, /hlg\.mp4|^Video, 5 seconds$/)).toHaveCount(0);
});
