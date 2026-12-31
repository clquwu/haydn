import { talks } from './support/calls';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, lock, openChannel, openChat, openTab, send, settingsRow, text, unlock } from './support/haydn';

// Needs the chat from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const crashes = (phone: Phone) => adb(phone, 'shell', 'logcat -d -s AndroidRuntime:E').split('\n').filter((line) => line.includes('FATAL')).length;

async function joinVoice(phone: Phone) {
  await openTab(phone, 'Spaces');
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await text(phone, 'town-hall').first().tap();
}

test('a call takes the microphone from a voice channel', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await joinVoice(alice);
  await expect(alice.screen.getByLabel('Leave voice channel')).toBeVisible();
  await alice.screen.getByLabel('Unmute').tap();

  await bob.screen.getByLabel('Audio call').tap();
  await alice.screen.getByLabel('Answer with audio').tap();
  await talks(alice);
  await talks(bob);
  // Leaving the channel must not take the call's sound with it.
  await wait(8);
  // Android 9 only says it in its list of changes.
  expect(adb(alice, 'shell', 'dumpsys audio | grep "Actual mode" || dumpsys audio | grep "setMode(" | tail -1')).toMatch(/COMMUNICATION|mode *= *3/i);
  await bob.screen.getByLabel('End call').tap();
  await expect(alice.screen.getByLabel('End call')).not.toBeVisible();
  await expect(alice.screen.getByLabel('Leave voice channel')).not.toBeVisible();
});

test('a call ends by itself when the other phone never connects', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await alice.screen.getByLabel('Audio call').tap();
  await expect(bob.screen.getByLabel('Answer with audio')).toBeVisible();
  adb(alice, 'shell', 'am', 'force-stop', APP);
  await bob.screen.getByLabel('Answer with audio').tap();
  await expect(bob.screen.getByLabel('End call')).toBeVisible();
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 65_000 });
  await alice.launchApp(APP);
  await openChat(alice, 'Bob');
  await send(alice, `Back again ${tag}`);
  await expect(text(bob, `Back again ${tag}`)).toBeVisible();
});

test('locking the phone during a call that nobody answers keeps the missed call', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  const before = crashes(bob);
  await openTab(bob, 'Chats');
  await openChat(alice, 'Bob');
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Audio call').tap();
  await expect(bob.screen.getByLabel('Answer with audio')).toBeVisible();
  lock(bob);
  try { await wait(55); } finally { await unlock(bob); }
  expect(crashes(bob)).toBe(before);
  // It can end by itself in between.
  if (await alice.screen.getByLabel('End call').isVisible()) await alice.screen.getByLabel('End call').tap({ timeout: 2_000 }).catch(() => {});
  adb(bob, 'shell', 'am start -n chat.haydn.app/.MainActivity');
  await openTab(bob, 'Chats');
  await expect(text(bob, /Missed audio call/).first()).toBeVisible();
});

test('locking the phone again and again never stops messages', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const before = crashes(bob);
  for (const phone of [alice, bob]) { await openTab(phone, 'Spaces'); await openChannel(phone, 'general'); }
  for (let i = 1; i <= 4; i++) {
    // The phone locks right after a live message, before anything was saved.
    await send(alice, `Before lock ${i} ${tag}`);
    await expect(text(bob, `Before lock ${i} ${tag}`)).toBeVisible();
    lock(bob);
    await send(alice, `While locked ${i} ${tag}`);
    await wait(3);
    await unlock(bob);
    adb(bob, 'shell', 'am start -n chat.haydn.app/.MainActivity');
    await expect(text(bob, `While locked ${i} ${tag}`)).toBeVisible({ timeout: 30_000 });
  }
  expect(crashes(bob)).toBe(before);
  // Saving still works: a message goes out, and is there after a restart.
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await send(bob, `Unlocked ${tag}`);
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await expect(text(alice, `Unlocked ${tag}`)).toBeVisible();
  adb(bob, 'shell', 'am', 'force-stop', APP);
  await bob.launchApp(APP);
  await openChat(bob, 'Alice');
  await expect(text(bob, `Unlocked ${tag}`)).toBeVisible();
});

test('nothing goes around a proxy that is down', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  const setProxy = async (value: string) => {
    await openTab(alice, 'You');
    await text(alice, /^Network/).first().scrollIntoViewIfNeeded();
    await text(alice, /^Network/).first().tap();
    const proxy = alice.screen.getByRole('textfield').first();
    await fill(proxy, value);
    await alice.screen.keyboard.hide();
    await text(alice, 'Save network settings').scrollIntoViewIfNeeded();
    await text(alice, 'Save network settings').tap();
    await expect(text(alice, 'Save network settings')).not.toBeVisible({ timeout: 30_000 });
  };
  await setProxy('127.0.0.1:9');
  try {
    await openTab(alice, 'Chats');
    await openChat(alice, 'Bob');
    await send(alice, `Through the proxy ${tag}`);
    await openTab(bob, 'Chats');
    await openChat(bob, 'Alice');
    await wait(20);
    await expect(text(bob, `Through the proxy ${tag}`)).not.toBeVisible();
  } finally {
    // Alice stays offline for every later test otherwise.
    await setProxy('');
  }
  await expect(text(bob, `Through the proxy ${tag}`)).toBeVisible({ timeout: 45_000 });
});

test('hiding the IP address ends a voice channel, where the others see it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  const hide = async () => { await (await settingsRow(alice, 'Hide my IP address from contacts')).tap(); };
  for (const phone of [alice, bob]) await joinVoice(phone);
  await expect(alice.screen.getByLabel('Leave voice channel')).toBeVisible({ timeout: 45_000 });
  await hide();
  try {
    await openTab(alice, 'Spaces');
    await expect(alice.screen.getByLabel('Leave voice channel')).not.toBeVisible();
    // Bob is still in it.
    await expect(bob.screen.getByLabel('Leave voice channel')).toBeVisible();
  } finally {
    await hide();
  }
  await bob.screen.getByLabel('Leave voice channel').tap();
});
