import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, lock, notifications, openActions, openChat, openTab, send, text, unlock } from './support/haydn';

// Needs the chat from 1-chat.test.ts. Phones that are set up in another way.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const restart = async (phone: Phone) => {
  adb(phone, 'shell', `am force-stop ${APP}; am start -n ${APP}/.MainActivity`);
  await wait(4);
};

test('on a phone set to Arabic the screens are mirrored and everything still works', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  test.skip(Number(adb(alice, 'shell', 'getprop ro.build.version.sdk')) < 33, 'Before Android 13 only the whole phone has a language');
  adb(alice, 'shell', `cmd locale set-app-locales ${APP} --locales ar-EG`);
  try {
    await restart(alice);
    await openChat(alice, 'Bob');
    await openChat(bob, 'Alice');
    const width = Number(/(\d+)x\d+\s*$/.exec(adb(alice, 'shell', 'wm size').trim())![1]);
    const back = await alice.screen.getByLabel('Back to chats').boundingBox();
    expect(back!.x).toBeGreaterThan(width / 2);
    await send(alice, `مرحبا ${tag}`);
    await expect(text(bob, `مرحبا ${tag}`)).toBeVisible();
    await send(bob, `Hello ${tag}`);
    await expect(text(alice, `Hello ${tag}`)).toBeVisible();
    await alice.screen.keyboard.hide();
    adb(alice, 'shell', 'screencap -p /sdcard/arabic-chat.png');
    await openActions(alice, `Hello ${tag}`);
    await alice.screen.getByLabel('Reply to message').tap();
    await send(alice, `Answer ${tag}`);
    await expect(text(bob, `Answer ${tag}`)).toBeVisible();
    for (const tab of ['Chats', 'Spaces', 'You'] as const) {
      await openTab(alice, tab);
      await wait(1);
      adb(alice, 'shell', `screencap -p /sdcard/arabic-${tab}.png`);
    }
  } finally {
    adb(alice, 'shell', `cmd locale set-app-locales ${APP} --locales ''`);
    await restart(alice);
  }
});

test('with “Do not disturb” on, messages and calls arrive without a sound and are there afterwards', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  await openChat(alice, 'Bob');
  await openTab(bob, 'Chats');
  adb(bob, 'shell', 'cmd notification set_dnd priority');
  lock(bob);
  try {
    await wait(2);
    await send(alice, `Quiet ${tag}`);
    await expect.poll(() => notifications(bob), { timeout: 45_000 }).toContain('You may have new messages');
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Audio call').tap();
    await expect.poll(() => notifications(bob), { timeout: 45_000 }).toMatch(/Incoming/);
    await alice.screen.getByLabel('End call').tap();
  } finally {
    await unlock(bob);
    adb(bob, 'shell', 'cmd notification set_dnd off');
    adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  }
  await openChat(bob, 'Alice');
  await expect(text(bob, `Quiet ${tag}`)).toBeVisible();
  await expect(text(bob, /^Missed/).last()).toBeVisible();
});

test('a name can be 64 bytes long, and no longer', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  const long = 'A'.repeat(64);
  await openChat(bob, 'Alice');
  await openTab(alice, 'You');
  await text(alice, 'Display name').first().tap();
  const field = alice.screen.getByRole('textfield').first();
  await fill(field, long);
  await alice.screen.keyboard.hide();
  await field.tap();
  adb(alice, 'shell', 'input text B');
  await expect(text(alice, 'Name limit reached. Try a shorter name.')).toBeVisible();
  await alice.screen.keyboard.hide();
  expect(await field.getText()).toContain(long);
  expect(await field.getText()).not.toContain('B');
  await text(alice, 'Save name').tap();
  await expect(text(bob, new RegExp(`is now called ${long}$`)).last()).toBeVisible();
  // The buttons at the top still have their room.
  await openTab(bob, 'Chats');
  await text(bob, long).first().tap();
  for (const label of ['Audio call', 'Video call', 'Chat info']) await expect(bob.screen.getByLabel(label)).toBeVisible();
  adb(bob, 'shell', 'screencap -p /sdcard/long-name.png');
  await fill(field, 'Alice');
  await alice.screen.keyboard.hide();
  await text(alice, 'Save name').tap();
  await expect(text(bob, /is now called Alice$/).last()).toBeVisible();
});
