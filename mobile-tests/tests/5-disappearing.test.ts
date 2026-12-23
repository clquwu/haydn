import { expect, test, type Phone } from './support/phones';
import { adb, openTab, send, text } from './support/haydn';

// Needs the private chat from 1-chat.test.ts and the group from 4-groups-spaces.test.ts.
const tag = Date.now().toString(36).slice(-4);

/** Whether the phone set its clock itself. Kept on the phone, so an interrupted run doesn't lose it. */
const BEFORE = 'haydn_test_auto_time';
const setting = (phone: Phone, name: string) => adb(phone, 'shell', `settings get global ${name}`).trim();
const setClock = (phone: Phone, minutes: number) => adb(phone, 'shell', `cmd alarm set-time ${Date.now() + minutes * 60_000}`);

/** Moves the phones' clocks. 0 returns them to this computer's time. */
function moveClocks(phones: Phone[], minutes: number) {
  for (const phone of phones) {
    if (setting(phone, BEFORE) === 'null') adb(phone, 'shell', `settings put global ${BEFORE} ${setting(phone, 'auto_time')}`);
    adb(phone, 'shell', 'settings put global auto_time 0');
    setClock(phone, minutes);
  }
}

function restoreClocks(phones: Phone[]) {
  for (const phone of phones) {
    const before = setting(phone, BEFORE);
    if (before === 'null') continue;
    setClock(phone, 0);
    adb(phone, 'shell', `settings put global auto_time ${before}`);
    adb(phone, 'shell', `settings delete global ${BEFORE}`);
  }
}

async function setTimer(phone: Phone, label: string) {
  await phone.screen.getByLabel('Chat info').tap();
  await text(phone, label).tap();
  await phone.screen.getByLabel('Close chat info').tap();
}

test.afterAll(({ phones: { alice, bob } }) => restoreClocks([alice, bob]));

test('messages disappear from both phones and stay gone', async ({ phones: { alice, bob } }) => {
  moveClocks([alice, bob], 0);
  await openTab(alice, 'Chats');
  await openTab(bob, 'Chats');
  await text(alice, 'Bob').first().tap();
  await text(bob, 'Alice').first().tap();
  await setTimer(alice, 'Off');
  await send(alice, `Keep ${tag}`);
  await expect(text(bob, `Keep ${tag}`)).toBeVisible();
  await setTimer(alice, '1 hour');
  await expect(text(bob, 'Alice set new messages to disappear after 1 hour').last()).toBeVisible();
  await send(alice, `Gone A ${tag}`);
  await expect(text(bob, `Gone A ${tag}`)).toBeVisible();
  // Bob never touched the timer, but Bob's messages must follow it too.
  await send(bob, `Gone B ${tag}`);
  await expect(text(alice, `Gone B ${tag}`)).toBeVisible();

  moveClocks([alice, bob], 61);
  for (const phone of [alice, bob]) {
    await expect(text(phone, `Gone A ${tag}`)).not.toBeVisible();
    await expect(text(phone, `Gone B ${tag}`)).not.toBeVisible();
    await expect(text(phone, `Keep ${tag}`)).toBeVisible();
  }

  // With the clock back, a message that was only hidden would show again.
  moveClocks([alice, bob], 0);
  await setTimer(bob, 'Off');
  await expect(text(alice, 'Bob turned off disappearing messages').last()).toBeVisible();
  await send(alice, `After ${tag}`);
  await expect(text(bob, `After ${tag}`)).toBeVisible();
  for (const phone of [alice, bob]) await expect(text(phone, `Gone A ${tag}`)).not.toBeVisible();
});

test('the timer works in a group', async ({ phones: { alice, bob } }) => {
  moveClocks([alice, bob], 0);
  await openTab(alice, 'Chats');
  await openTab(bob, 'Chats');
  await text(alice, /^Trip /).first().tap();
  await text(bob, /^Trip /).first().tap();
  await setTimer(alice, '1 hour');
  await expect(text(bob, 'Alice set new messages to disappear after 1 hour').last()).toBeVisible();
  await send(bob, `Group gone ${tag}`);
  await expect(text(alice, `Group gone ${tag}`)).toBeVisible();
  moveClocks([alice, bob], 61);
  for (const phone of [alice, bob]) await expect(text(phone, `Group gone ${tag}`)).not.toBeVisible();
  moveClocks([alice, bob], 0);
  await setTimer(alice, 'Off');
  await expect(text(bob, 'Alice turned off disappearing messages').last()).toBeVisible();
});
