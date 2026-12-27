import { APP, expect, test, type Phone } from './support/phones';
import { adb, lock, notifications, openChat, openTab, send, text, unlock } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts. The privacy switches of the settings that no other test uses.
const tag = Date.now().toString(36).slice(-4);
const timer = /^\d\d:\d\d$/;
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const back = async (phone: Phone) => { adb(phone, 'shell', 'input keyevent KEYCODE_BACK'); await wait(1); };

async function flip(phone: Phone, title: string) {
  await openTab(phone, 'You');
  const row = text(phone, title).first();
  for (let i = 0; i < 7 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  await row.tap();
  await wait(1);
  await back(phone);
}

test('the notice about who can read a chat can be turned off, also for later', async ({ phones: { alice } }) => {
  test.setTimeout(150_000);
  const notice = text(alice, 'Only people in this chat can read messages');
  await flip(alice, 'Privacy notice in chats');
  try {
    adb(alice, 'shell', `am force-stop ${APP}; am start -n ${APP}/.MainActivity`);
    await wait(4);
    await openChat(alice, 'Bob');
    await alice.screen.keyboard.hide();
    for (let i = 0; i < 12; i++) adb(alice, 'shell', 'input swipe 540 700 540 1900 150');
    await expect(notice).not.toBeVisible();
  } finally {
    await flip(alice, 'Privacy notice in chats');
  }
  await openChat(alice, 'Bob');
  for (let i = 0; i < 25 && !(await notice.isVisible()); i++) adb(alice, 'shell', 'input swipe 540 700 540 1900 150');
  await expect(notice).toBeVisible();
});

test('a call connects with and without the hidden address, and says which', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const call = async (says: string) => {
    await openChat(alice, 'Bob');
    await openTab(bob, 'Chats');
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Audio call').tap();
    await bob.screen.getByLabel('Answer with audio').tap();
    for (const phone of [alice, bob]) {
      await expect(text(phone, timer)).toBeVisible();
      await expect(text(phone, new RegExp(says))).toBeVisible();
    }
    await wait(5);
    for (const phone of [alice, bob]) await expect(text(phone, timer)).toBeVisible();
    await alice.screen.getByLabel('End call').tap();
    await wait(3);
  };
  await call('Direct connections allowed');
  for (const phone of [alice, bob]) await flip(phone, 'Hide my IP address from contacts');
  try {
    await call('Call server required');
  } finally {
    for (const phone of [alice, bob]) await flip(phone, 'Hide my IP address from contacts');
  }
  await call('Direct connections allowed');
});

test('during a call, the other person’s name is on the lock screen only when that is turned on', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  /** Calls, answers, locks Bob's phone, and reads what its notifications say. */
  const locked = async () => {
    await openChat(alice, 'Bob');
    await openTab(bob, 'Chats');
    await send(alice, `Before the call ${Date.now()}`);
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Audio call').tap();
    await bob.screen.getByLabel('Answer with audio').tap();
    await expect(text(bob, timer)).toBeVisible();
    lock(bob);
    try {
      await wait(4);
      return notifications(bob);
    } finally {
      await alice.screen.getByLabel('End call').tap();
      await wait(2);
      await unlock(bob);
      adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
      await wait(2);
    }
  };
  expect(await locked()).not.toMatch(/Alice|Before the call/);
  await flip(bob, 'Hide details when locked');
  try {
    const shown = await locked();
    expect(shown).toMatch(/Alice/);
    // What was written stays hidden either way.
    expect(shown).not.toMatch(/Before the call/);
  } finally {
    await flip(bob, 'Hide details when locked');
  }
});

test('an alert about a message never says who wrote or what', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await openTab(bob, 'Chats');
  lock(bob);
  try {
    await wait(2);
    await openChat(alice, 'Bob');
    await send(alice, `Hidden ${tag}`);
    await expect.poll(() => notifications(bob), { timeout: 45_000 }).toContain('You may have new messages');
    expect(notifications(bob)).not.toMatch(new RegExp(`Alice|Hidden ${tag}`));
  } finally {
    await unlock(bob);
    adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  }
});
