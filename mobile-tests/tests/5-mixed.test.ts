import { APP, expect, test, type Phone } from './support/phones';
import { adb, arrivesBelow, enterPin, field, fill, joinSpace, notifications, openActions, openChannel, openChat, openFiles, openTab, pushFixture, send, tapAdd, tapNewestPhoto, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts and the group from 4-groups-spaces.test.ts. Things that work alone, used together.
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const tag = Date.now().toString(36).slice(-4);
const timer = /^\d\d:\d\d$/;
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const open = (phone: Phone) => adb(phone, 'shell', `am start -n ${APP}/.MainActivity`);
const inside = async (phone: Phone) => await phone.screen.getByLabel('New chat').isVisible() || await phone.screen.getByLabel('Attach photo or file').isVisible();

function clocks(phones: Phone[], minutes: number | null) {
  for (const phone of phones) {
    adb(phone, 'shell', `settings put global auto_time 0; cmd alarm set-time ${Date.now() + (minutes ?? 0) * 60_000}`);
    if (minutes === null) adb(phone, 'shell', 'settings put global auto_time 1');
  }
}

async function setTimer(phone: Phone, label: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Chat info').tap();
  await text(phone, label).tap();
  await phone.screen.getByLabel('Close chat info').tap();
}

test('photos, files, answers and reactions disappear too', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  const name = `gone-${tag}.txt`;
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  try {
    await setTimer(alice, '1 hour');
    await expect(text(bob, 'Alice set new messages to disappear after 1 hour').last()).toBeVisible();
    await send(alice, `Gone first ${tag}`);
    await expect(text(bob, `Gone first ${tag}`)).toBeVisible();
    await openActions(bob, `Gone first ${tag}`);
    await text(bob, '❤️').tap();
    await expect(text(alice, /^❤️/).last()).toBeVisible();
    await openActions(bob, `Gone first ${tag}`);
    await bob.screen.getByLabel('Reply to message').tap();
    await send(bob, `Gone answer ${tag}`);
    await expect(text(alice, `Gone answer ${tag}`)).toBeVisible();
    await alice.screen.keyboard.hide();
    pushFixture(alice, 'notes.txt', `/sdcard/Download/${name}`);
    await alice.screen.getByLabel('Attach photo or file').tap();
    await openFiles(alice);
    await text(alice, name).first().tap();
    // It isn't asked any more once somebody turned that off.
    await wait(2);
    if (await text(alice, 'Send file?').isVisible()) await text(alice, 'Send').tap();
    await expect(text(bob, name).last()).toBeVisible({ timeout: 30_000 });
    pushFixture(alice, 'photo.png', `/sdcard/Pictures/gone-${tag}.png`);
    await alice.screen.getByLabel('Attach photo or file').tap();
    await text(alice, 'Photo').tap();
    await tapNewestPhoto(alice);
    await arrivesBelow(bob, bob.screen.getByLabel('Photo', { exact: true }), name);
    clocks([alice, bob], 61);
    for (const phone of [alice, bob]) {
      await phone.screen.keyboard.hide();
      for (const gone of [`Gone first ${tag}`, `Gone answer ${tag}`, name]) await expect(text(phone, gone)).not.toBeVisible({ timeout: 45_000 });
    }
  } finally {
    clocks([alice, bob], null);
    await setTimer(alice, 'Off');
  }
  await send(alice, `Stays ${tag}`);
  await expect(text(bob, `Stays ${tag}`)).toBeVisible();
});

test('while Haydn is locked, nothing counts as read, and a call waits behind the lock', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  const turn = async () => {
    await openTab(bob, 'You');
    const row = text(bob, 'Screen lock for Haydn').first();
    for (let i = 0; i < 7 && !(await row.isVisible()); i++) await bob.screen.swipe('up');
    await row.tap();
    await wait(2);
    await enterPin(bob, () => text(bob, 'Screen lock for Haydn').isVisible());
  };
  await turn();
  try {
    await openChat(bob, 'Alice');
    adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
    await wait(34);
    await openChat(alice, 'Bob');
    await send(alice, `Behind the lock ${tag}`);
    await alice.screen.keyboard.hide();
    open(bob);
    await wait(5);
    await expect(text(bob, `Behind the lock ${tag}`)).not.toBeVisible();
    await expect(text(alice, /^Sent (· )?\d|^\d\d:\d\d$/).last()).toBeVisible();
    await expect(text(alice, /^Read/).last()).not.toBeVisible();
    await enterPin(bob, () => inside(bob));
    await openChat(bob, 'Alice');
    await expect(text(bob, `Behind the lock ${tag}`)).toBeVisible();
    await expect(text(alice, /^Read (· )?\d/).last()).toBeVisible({ timeout: 45_000 });

    adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
    await wait(34);
    await alice.screen.getByLabel('Audio call').tap();
    await expect.poll(() => notifications(bob), { timeout: 30_000 }).toMatch(/Incoming/);
    open(bob);
    await enterPin(bob, () => bob.screen.getByLabel('Answer with audio').isVisible());
    await bob.screen.getByLabel('Answer with audio').tap();
    for (const phone of [alice, bob]) await expect(text(phone, timer)).toBeVisible();
    await alice.screen.getByLabel('End call').tap();
    await wait(2);
  } finally {
    // The tests after this one need Haydn open.
    open(bob);
    await wait(2);
    if (await bob.screen.getByLabel('End call').isVisible()) await bob.screen.getByLabel('End call').tap();
    await enterPin(bob, () => inside(bob));
    await turn();
  }
});

test('a group never says who has read', async ({ phones: { alice, bob } }) => {
  await openTab(alice, 'Chats');
  await openTab(bob, 'Chats');
  await text(alice, /^Trip /).first().tap();
  await text(bob, /^Trip /).first().tap();
  await send(alice, `Everybody ${tag}`);
  await expect(text(bob, `Everybody ${tag}`)).toBeVisible();
  await wait(8);
  await expect(text(alice, /^Read (· )?\d/)).not.toBeVisible();
});

test('several Spaces keep apart what belongs to them', async ({ phones: { alice, bob } }) => {
  test.setTimeout(400_000);
  const names = [`One ${tag}`, `Two ${tag}`];
  for (const name of names) {
    await openTab(alice, 'Spaces');
    await tapAdd(alice);
    await text(alice, 'Create Space').first().tap();
    await fill(alice.screen.getByRole('textfield').first(), name);
    await fill(alice.screen.getByRole('textfield').last(), HUB);
    await alice.screen.keyboard.hide();
    await text(alice, 'Create Space').last().tap();
    await expect(text(alice, name).first()).toBeVisible();
    await text(alice, 'Invite').first().tap();
    const id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
    const code = await text(alice, /^[0-9a-f]{24}$/).getText();
    await alice.screen.getByLabel('Close sheet').first().tap();
    await openTab(bob, 'Spaces');
    await joinSpace(bob, name, `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`);
    await openChannel(alice, 'general');
    await send(alice, `Only in ${name}`);
    await openChannel(bob, 'general');
    await expect(text(bob, `Only in ${name}`)).toBeVisible();
  }
  // The first word of the name is below its picture.
  const go = async (phone: Phone, name: string) => {
    await openTab(phone, 'Spaces');
    await text(phone, name.split(' ')[0]).first().tap();
    await expect(text(phone, name).first()).toBeVisible();
  };
  await fill(bob.screen.getByRole('textfield').last(), `Not sent ${tag}`);
  await go(bob, names[0]);
  await openChannel(bob, 'general');
  await expect(text(bob, `Only in ${names[0]}`)).toBeVisible();
  await expect(text(bob, `Only in ${names[1]}`)).not.toBeVisible();
  await expect(text(bob, `Not sent ${tag}`)).not.toBeVisible();
  // Something new in the other one shows there, and only until it is opened.
  await send(alice, `News ${tag}`);
  await bob.screen.keyboard.hide();
  await bob.screen.getByLabel('Show channels or swipe right').tap();
  await expect(bob.screen.getByLabel('1 unread').first()).toBeVisible({ timeout: 45_000 });
  await go(bob, names[1]);
  await openChannel(bob, 'general');
  await expect(text(bob, `News ${tag}`)).toBeVisible();
  await expect(text(bob, `Not sent ${tag}`)).toBeVisible();
  await fill(field(bob, 0), '');
  await bob.screen.keyboard.hide();
  await bob.screen.getByLabel('Show channels or swipe right').tap();
  await expect(bob.screen.getByLabel('1 unread')).not.toBeVisible();
});

test('a post written without a network is sent once, also after Haydn was closed', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openChannel(alice, 'general');
  await openChannel(bob, 'general');
  adb(bob, 'shell', 'cmd connectivity airplane-mode enable');
  try {
    await wait(3);
    await fill(bob.screen.getByRole('textfield').last(), `Offline ${tag}`);
    await bob.screen.getByLabel('Send message').tap();
    await wait(3);
    adb(bob, 'shell', `am force-stop ${APP}`);
  } finally {
    adb(bob, 'shell', 'cmd connectivity airplane-mode disable');
  }
  await wait(5);
  open(bob);
  await wait(4);
  await openTab(bob, 'Spaces');
  await openChannel(bob, 'general');
  const retry = text(bob, 'Try again').first();
  await wait(10);
  if (!(await text(alice, `Offline ${tag}`).isVisible()) && await retry.isVisible()) await retry.tap();
  await expect(text(alice, `Offline ${tag}`)).toBeVisible({ timeout: 45_000 });
  await wait(5);
  await expect(text(alice, `Offline ${tag}`)).toHaveCount(1);
});
