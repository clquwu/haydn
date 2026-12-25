import { expect, test, type Phone } from './support/phones';
import { adb, arrivesBelow, openChat, openFiles, openTab, pushFixture, send, showRecent, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts, and `turnserver` (brew install coturn).
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const setting = (phone: Phone, name: string, value: string) => adb(phone, 'shell', 'settings', 'put', 'system', name, value);
const turn = async (phone: Phone, sideways: boolean) => {
  setting(phone, 'accelerometer_rotation', '0');
  setting(phone, 'user_rotation', sideways ? '1' : '0');
  await wait(1.5);
};
const setDark = (phone: Phone, dark: boolean) => adb(phone, 'shell', 'cmd', 'uimode', 'night', dark ? 'yes' : 'no');

test.beforeEach(async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  for (const phone of [alice, bob]) await phone.screen.keyboard.hide();
});

test.afterEach(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) { await turn(phone, false); setting(phone, 'font_scale', '1.0'); }
  setDark(alice, false);
  setDark(bob, true);
});

test('a file chosen while the phone is turned is offered in the same chat', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  const name = `turned-${tag}.txt`;
  pushFixture(alice, 'notes.txt', `/sdcard/Download/${name}`);
  await alice.screen.getByLabel('Attach photo or file').tap();
  await openFiles(alice);
  await expect(text(alice, name).first()).toBeVisible();
  await turn(alice, true);
  await turn(alice, false);
  await text(alice, name).first().tap();
  await expect(text(alice, 'Send file?')).toBeVisible();
  await turn(alice, true);
  await expect(text(alice, 'Send file?')).toBeVisible();
  await turn(alice, false);
  await text(alice, 'Send').last().tap();
  await expect(text(bob, name).last()).toBeVisible();
  adb(alice, 'shell', `rm /sdcard/Download/${name}`);
});

test('a GIF from the phone is sent once while the phone is turned', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  pushFixture(alice, 'moving.gif', `/sdcard/Pictures/turning-${tag}.gif`);
  await send(alice, `Before the GIF ${tag}`);
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await showRecent(alice);
  await text(alice, /^((Photo|GIF|Animated).* taken on|turning-)/i).first().tap();
  await expect(text(alice, 'Send GIF?')).toBeVisible();
  await text(alice, 'Send').last().tap();
  await turn(alice, true);
  await turn(alice, false);
  await arrivesBelow(bob, bob.screen.getByLabel('Animated GIF', { exact: true }), `Before the GIF ${tag}`);
  await wait(8);
  // The next message is right below a single one.
  await send(alice, `After the GIF ${tag}`);
  await expect(text(bob, `After the GIF ${tag}`)).toBeVisible();
  const [above, below] = [(await text(bob, `Before the GIF ${tag}`).boundingBox())!.y, (await text(bob, `After the GIF ${tag}`).boundingBox())!.y];
  const gifs = bob.screen.getByLabel('Animated GIF', { exact: true });
  let between = 0;
  for (let i = 0; i < await gifs.count(); i++) {
    const y = (await gifs.nth(i).boundingBox())?.y ?? -1;
    if (y > above && y < below) between++;
  }
  expect(between).toBe(1);
});

test('chat info stays open while the phone is turned and its look changes', async ({ phones: { alice } }) => {
  await alice.screen.getByLabel('Chat info').tap();
  for (const sideways of [true, false]) {
    await turn(alice, sideways);
    await expect(alice.screen.getByLabel('Close chat info')).toBeVisible();
  }
  for (const dark of [true, false]) {
    setDark(alice, dark);
    await wait(2);
    await expect(alice.screen.getByLabel('Close chat info')).toBeVisible();
  }
  await alice.screen.getByLabel('Close chat info').tap();
});

test('a call goes on when the phone changes between light and dark', async ({ phones: { alice, bob } }) => {
  const timer = /^\d\d:\d\d$/;
  await alice.screen.getByLabel('Audio call').tap();
  await bob.screen.getByLabel('Answer with audio').tap();
  for (const phone of [alice, bob]) await expect(text(phone, timer)).toBeVisible();
  for (const dark of [true, false]) {
    for (const phone of [alice, bob]) setDark(phone, dark);
    await wait(3);
    for (const phone of [alice, bob]) await expect(text(phone, timer)).toBeVisible();
  }
  await alice.screen.getByLabel('End call').tap();
  for (const phone of [alice, bob]) await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible();
});

test('everything needed can be reached with the largest text', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  setting(alice, 'font_scale', '2.0');
  await wait(3);
  await openChat(alice, 'Bob');
  await send(alice, `Large text ${tag}`);
  await expect(text(bob, `Large text ${tag}`)).toBeVisible();
  await alice.screen.keyboard.hide();
  for (const label of ['Audio call', 'Video call', 'Chat info', 'Record a voice note', 'Attach photo or file']) {
    await expect(alice.screen.getByLabel(label)).toBeVisible();
  }
  await alice.screen.getByLabel('Audio call').tap();
  await bob.screen.getByLabel('Answer with audio').tap();
  await expect(text(alice, /^\d\d:\d\d$/)).toBeVisible();
  for (const label of ['Mute microphone', 'Turn speaker on', 'End call']) await expect(alice.screen.getByLabel(label)).toBeVisible();
  await alice.screen.getByLabel('End call').tap();
  for (const tab of ['Chats', 'Spaces', 'You'] as const) await openTab(alice, tab);
  const last = text(alice, 'Delete account').first();
  for (let i = 0; i < 25 && !(await last.isVisible()); i++) await alice.screen.swipe('up');
  await expect(last).toBeVisible();
  await openTab(alice, 'Chats');
});
