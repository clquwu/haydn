import { APP, expect, test } from './support/phones';
import { adb, arrivesBelow, lock, notifications, openChat, openTab, send, text, unlock } from './support/haydn';

// Needs the chat from 1-chat.test.ts, and `turnserver` (brew install coturn).
const tag = Date.now().toString(36).slice(-4);

test('a voice note is sent once when the phone is turned while it is reviewed and sent', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  const turn = (to: number) => adb(alice, 'shell', `settings put system accelerometer_rotation 0; settings put system user_rotation ${to}`);
  for (const [phone, other] of [[alice, 'Bob'], [bob, 'Alice']] as const) { await openTab(phone, 'Chats'); await openChat(phone, other); }
  await send(alice, `Before the review ${tag}`);
  await expect(text(bob, `Before the review ${tag}`)).toBeVisible();
  for (const phone of [alice, bob]) await phone.screen.keyboard.hide();
  await alice.screen.getByLabel('Record a voice note').tap();
  await expect(text(alice, /^Recording · [3-9]s/)).toBeVisible();
  await alice.screen.getByLabel('Review recording').tap();
  await expect(text(alice, /^Review voice note · /)).toBeVisible();
  try {
    turn(1);
    await expect(text(alice, /^Review voice note · /)).toBeVisible();
    await alice.screen.getByLabel('Send voice note').tap();
    turn(0);
  } finally {
    turn(0);
  }
  await arrivesBelow(bob, bob.screen.getByLabel('Play voice note'), `Before the review ${tag}`, 45_000);
  await expect(text(alice, /^Review voice note · /)).not.toBeVisible();
  await send(alice, `After the review ${tag}`);
  await expect(text(bob, `After the review ${tag}`)).toBeVisible();
  // Once, not twice.
  const from = (await text(bob, `Before the review ${tag}`).boundingBox())!.y;
  const notes = bob.screen.getByLabel('Play voice note');
  let below = 0;
  for (let i = 0; i < await notes.count(); i++) if ((await notes.nth(i).boundingBox())!.y > from) below++;
  expect(below).toBe(1);
});

test('a video call goes on when the phone changes between light and dark', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  for (const [phone, other] of [[alice, 'Bob'], [bob, 'Alice']] as const) { await openTab(phone, 'Chats'); await openChat(phone, other); await phone.screen.keyboard.hide(); }
  await alice.screen.getByLabel('Video call').tap();
  await bob.screen.getByLabel('Answer with video').tap();
  for (const phone of [alice, bob]) await expect(text(phone, /^\d\d:\d\d$/)).toBeVisible({ timeout: 45_000 });
  try {
    adb(alice, 'shell', 'cmd uimode night yes');
    await new Promise((done) => setTimeout(done, 3_000));
    for (const phone of [alice, bob]) await expect(text(phone, /^\d\d:\d\d$/)).toBeVisible();
  } finally {
    adb(alice, 'shell', 'cmd uimode night no');
  }
  await new Promise((done) => setTimeout(done, 3_000));
  for (const phone of [alice, bob]) await expect(text(phone, /^\d\d:\d\d$/)).toBeVisible();
  await alice.screen.getByLabel('End call').tap();
  await expect(bob.screen.getByLabel('End call')).not.toBeVisible();
});

test('a call answered on the lock screen connects when the phone is turned before the PIN', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  for (const [phone, other] of [[alice, 'Bob'], [bob, 'Alice']] as const) { await openTab(phone, 'Chats'); await openChat(phone, other); await phone.screen.keyboard.hide(); }
  lock(alice);
  try {
    await new Promise((done) => setTimeout(done, 3_000));
    await bob.screen.getByLabel('Audio call').tap();
    await expect.poll(() => notifications(alice), { timeout: 25_000 }).toContain('Incoming call');
    if (!(await text(alice, /Answer/).first().isVisible())) await alice.screen.getByLabel('Expand').first().tap();
    await text(alice, /Answer/).first().tap();
    adb(alice, 'shell', 'sleep 2; settings put system accelerometer_rotation 0; settings put system user_rotation 1; sleep 3; input text 1234; sleep 1; input keyevent KEYCODE_ENTER');
    for (const phone of [alice, bob]) await expect(text(phone, /^\d\d:\d\d$/)).toBeVisible({ timeout: 45_000 });
    adb(alice, 'shell', 'settings put system user_rotation 0');
    await new Promise((done) => setTimeout(done, 3_000));
    for (const phone of [alice, bob]) await expect(text(phone, /^\d\d:\d\d$/)).toBeVisible();
    await bob.screen.getByLabel('End call').tap();
  } finally {
    adb(alice, 'shell', 'settings put system user_rotation 0');
    await unlock(alice);
  }
  adb(alice, 'shell', `am start -n ${APP}/.MainActivity`);
  await openTab(alice, 'Chats');
});
