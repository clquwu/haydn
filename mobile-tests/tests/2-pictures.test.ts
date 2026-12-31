import { execFileSync } from 'node:child_process';
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { talks } from './support/calls';
import { expect, serial, test, type Phone } from './support/phones';
import { adb, openChat, openTab, text } from './support/haydn';

// Takes pictures of the light app for somebody to look at. Needs 1-chat.test.ts and 4-groups-spaces.test.ts.
test.skip(!process.env.HAYDN_PICTURES, 'HAYDN_PICTURES is not set');
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const folder = process.env.HAYDN_PICTURES ?? '';
async function shoot(phone: Phone, name: string) {
  await wait(1.5);
  mkdirSync(folder, { recursive: true });
  writeFileSync(join(folder, `${name}.png`), execFileSync('adb', ['-s', serial(phone), 'exec-out', 'screencap', '-p'], { maxBuffer: 64 * 1024 * 1024 }));
}
const back = async (phone: Phone) => { adb(phone, 'shell', 'input keyevent KEYCODE_BACK'); await wait(1); };
const turn = async (phone: Phone, to: number) => {
  adb(phone, 'shell', `settings put system accelerometer_rotation 0; settings put system user_rotation ${to}`);
  await wait(3);
};

test('a video call looks right however either phone is held', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  for (const phone of [alice, bob]) await phone.screen.keyboard.hide();
  await alice.screen.getByLabel('Video call').tap();
  await bob.screen.getByLabel('Answer with video').tap();
  try {
    await talks(alice);
    await shoot(alice, 'call-upright-alice');
    await shoot(bob, 'call-upright-bob');
    for (const to of [1, 3]) {
      await turn(alice, to);
      await shoot(alice, `call-turned-${to}-alice`);
      await shoot(bob, `call-turned-${to}-bob`);
    }
  } finally {
    await turn(alice, 0);
    await alice.screen.getByLabel('End call').tap();
  }
});

test('the light app, screen by screen', async ({ phones: { alice } }) => {
  test.setTimeout(300_000);
  await openTab(alice, 'Chats');
  await shoot(alice, 'chats');
  await alice.screen.getByLabel('New chat').tap();
  await shoot(alice, 'new-chat');
  await back(alice);
  await openChat(alice, 'Bob');
  await alice.screen.keyboard.hide();
  await shoot(alice, 'chat');
  await alice.screen.getByLabel('Chat info').tap();
  await shoot(alice, 'chat-info');
  await alice.screen.getByLabel('Close chat info').tap();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await shoot(alice, 'attach');
  await back(alice);
  await alice.screen.getByLabel('GIFs').tap();
  await shoot(alice, 'gifs');
  await back(alice);
  await openTab(alice, 'Spaces');
  await shoot(alice, 'space');
  const channels = alice.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await shoot(alice, 'channels');
  await alice.screen.getByLabel('Space info and members').first().tap();
  await shoot(alice, 'space-info');
  await back(alice);
  await openTab(alice, 'You');
  await shoot(alice, 'you');
  for (const n of [1, 2, 3]) { await alice.screen.swipe('up'); await shoot(alice, `you-${n}`); }
  const remove = text(alice, 'Delete account');
  if (await remove.isVisible()) { await remove.tap(); await shoot(alice, 'delete-account'); }
});
