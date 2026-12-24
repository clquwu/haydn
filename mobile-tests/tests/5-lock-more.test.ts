import { APP, expect, test, type Phone } from './support/phones';
import { adb, enterPin, lock, notifications, openChat, openTab, pushFixture, send, text, unlock } from './support/haydn';

// Needs the chat from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

async function toggle(phone: Phone, label: string) {
  await openTab(phone, 'You');
  const row = text(phone, label).first();
  for (let i = 0; i < 8 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  await row.scrollIntoViewIfNeeded();
  await row.tap();
  await wait(2);
}

test('a file chosen while Haydn got locked is not sent', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const name = `late-${tag}.txt`;
  pushFixture(alice, 'notes.txt', `/sdcard/Download/${name}`);
  const turnLock = async () => {
    await toggle(alice, 'Screen lock for Haydn');
    await enterPin(alice, () => text(alice, 'Screen lock for Haydn').isVisible());
  };
  await turnLock();
  try {
    await openTab(alice, 'Chats');
    await openChat(alice, 'Bob');
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Attach photo or file').tap();
    await text(alice, 'File').tap();
    await expect(text(alice, name).first()).toBeVisible();
    await wait(35);
    await text(alice, name).first().tap();
    await wait(2);
    await expect(text(alice, 'Send file?')).not.toBeVisible();
    await enterPin(alice, async () => await alice.screen.getByLabel('New chat').isVisible() || await alice.screen.getByLabel('Attach photo or file').isVisible());
    await openChat(bob, 'Alice');
    await expect(text(bob, name)).not.toBeVisible();
    await openChat(alice, 'Bob');
    await send(alice, `Unlocked again ${tag}`);
    await expect(text(bob, `Unlocked again ${tag}`)).toBeVisible();
  } finally {
    await turnLock();
    adb(alice, 'shell', `rm /sdcard/Download/${name}`);
  }
});

test('a message on a locked phone alerts once, and the next one again', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  const ours = () => notifications(bob).split('NotificationRecord').join('\n');
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await openTab(bob, 'Chats');
  lock(bob);
  try {
    await send(alice, `First alert ${tag}`);
    await expect.poll(ours, { timeout: 25_000 }).toContain('You may have new messages');
  } finally {
    await unlock(bob);
  }
  // Without the lock, the names may show, but still only one alert for the same message.
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await wait(20);
  expect(ours().match(/You may have new messages|First alert/g)?.length ?? 0).toBeLessThanOrEqual(2);
  lock(bob);
  try {
    await send(alice, `Second alert ${tag}`);
    await expect.poll(ours, { timeout: 25_000 }).toContain('You may have new messages');
  } finally {
    await unlock(bob);
  }
  adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  await openChat(bob, 'Alice');
  for (const word of ['First', 'Second']) await expect(text(bob, `${word} alert ${tag}`)).toHaveCount(1);
});

test('a voice channel goes on with "Stay connected" off and Haydn in the background', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  const spaces = async (phone: Phone) => {
    await openTab(phone, 'Spaces');
    const channels = phone.screen.getByLabel('Show channels or swipe right');
    if (await channels.isVisible()) await channels.tap();
  };
  await toggle(bob, 'Stay connected');
  try {
    for (const phone of [alice, bob]) {
      await spaces(phone);
      await text(phone, 'town-hall').first().tap();
      await expect(text(phone, 'Voice connected')).toBeVisible();
    }
    adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
    lock(bob);
    await wait(25);
    await expect(text(alice, /1 peer/)).toBeVisible();
  } finally {
    await unlock(bob);
    adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
    for (const phone of [alice, bob]) if (await phone.screen.getByLabel('Leave voice channel').isVisible()) await phone.screen.getByLabel('Leave voice channel').tap();
    await toggle(bob, 'Stay connected');
  }
});
