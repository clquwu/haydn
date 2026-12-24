import { APP, expect, test, type Phone } from './support/phones';
import { adb, lock, notifications, openChannel, openChat, openTab, send, setOffline, text, unlock } from './support/haydn';

// Needs the chat from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts, which Alice owns and Bob is in.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const open = (phone: Phone) => adb(phone, 'shell', `am start -n ${APP}/.MainActivity`);

async function showChannels(phone: Phone) {
  await openTab(phone, 'Spaces');
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
}

async function joinVoice(...phones: Phone[]) {
  for (const phone of phones) {
    await showChannels(phone);
    if (!(await phone.screen.getByLabel('Leave voice channel').isVisible())) await text(phone, 'town-hall').first().tap();
    await expect(text(phone, 'Voice connected')).toBeVisible();
  }
}

async function tap(phone: Phone, label: string, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  await found.scrollIntoViewIfNeeded();
  await found.tap();
}

async function openInfo(phone: Phone, section: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').tap();
  await tap(phone, section);
}

async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}

test('a voice channel goes on while the phone is locked or another app is open', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await joinVoice(alice, bob);
  await bob.screen.getByLabel('Unmute').tap();
  await expect(text(alice, 'Muted')).toHaveCount(1);
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await expect.poll(() => notifications(bob)).toMatch(/voice|microphone/i);
  await wait(10);
  await expect(text(alice, /1 peer/)).toBeVisible();
  await expect(text(alice, 'Muted')).toHaveCount(1);
  lock(bob);
  try {
    await wait(15);
    await expect(text(alice, /1 peer/)).toBeVisible();
    await expect(text(alice, 'Muted')).toHaveCount(1);
  } finally {
    await unlock(bob);
  }
  open(bob);
  await expect(text(bob, 'Voice connected')).toBeVisible();
});

test('a chat keeps the microphone of a voice channel alone', async ({ phones: { alice, bob } }) => {
  await joinVoice(alice, bob);
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await bob.screen.keyboard.hide();
  await bob.screen.getByLabel('Record a voice note').tap();
  await wait(2);
  await expect(text(bob, /^Recording · /)).not.toBeVisible();
  await expect(text(alice, /1 peer/)).toBeVisible();
});

test('a raised hand is up again after the network was gone', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await joinVoice(alice, bob);
  for (const phone of [alice, bob]) { await openChannel(phone, 'general'); await openInfo(phone, 'Audio stage'); }
  const button = async (label: string) => {
    const found = alice.screen.getByLabel(label);
    await found.scrollIntoViewIfNeeded();
    return found;
  };
  await (await button('Move to audience, Bob')).tap();
  await tap(bob, 'Raise hand');
  await expect(text(alice, /Bob.*hand/i).first()).toBeVisible();
  setOffline(bob, true);
  try { await wait(12); } finally { setOffline(bob, false); }
  await expect(text(bob, 'Lower hand')).toBeVisible({ timeout: 60_000 });
  await expect(text(alice, /Bob.*hand/i).first()).toBeVisible({ timeout: 60_000 });
  await (await button('Invite to speak, Bob')).tap();
  await expect(text(bob, 'Raise hand').or(text(bob, 'Lower hand')).first()).not.toBeVisible();
  for (const phone of [alice, bob]) await closeSheet(phone);
});

test('somebody who is removed from the Space also leaves its voice channel', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await showChannels(alice);
  await text(alice, 'Invite').first().tap();
  const [id, code] = [await text(alice, /^sp-[0-9a-f]{32}$/).getText(), await text(alice, /^[0-9a-f]{24}$/).getText()];
  await alice.screen.getByLabel('Close sheet').first().tap();
  await joinVoice(alice, bob);
  await openChannel(alice, 'general');
  await openInfo(alice, 'Members');
  await tap(alice, 'Bob');
  await tap(alice, 'Kick member');
  await tap(alice, 'Kick member', true);
  await expect(text(alice, 'Member removed.')).toBeVisible();
  await closeSheet(alice);
  await expect(bob.screen.getByLabel('Leave voice channel')).not.toBeVisible({ timeout: 60_000 });
  await expect.poll(() => notifications(bob), { timeout: 30_000 }).not.toMatch(/in a voice channel|microphone/i);
  await showChannels(alice);
  await expect(text(alice, /1 peer/)).not.toBeVisible();
  await alice.screen.getByLabel('Leave voice channel').tap();

  const hub = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
  await bob.openUrl(`haydn://space/${id}?code=${code}&hub=${encodeURIComponent(hub)}`);
  await text(bob, 'Join Space').last().tap();
  await expect(text(bob, '2 members')).toBeVisible();
  for (const phone of [alice, bob]) await openChannel(phone, 'general');
  await send(bob, `Back in ${tag}`);
  await expect(text(alice, `Back in ${tag}`)).toBeVisible();
});
