import { APP, expect, test, type Phone } from './support/phones';
import { adb, allow, lock, notifications, openActions, openChannel, openTab, send, text, unlock } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, which Alice owns and Bob has joined.
const tag = Date.now().toString(36).slice(-4);
const composer = (phone: Phone) => phone.screen.getByRole('textfield').last();
const wait = (seconds: number) => new Promise((next) => setTimeout(next, seconds * 1_000));
const home = (phone: Phone) => adb(phone, 'shell', 'input keyevent KEYCODE_HOME');

test.beforeAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    allow(phone);
    await phone.launchApp(APP);
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
  }
});

/** Chooses what alerts in the Space that is open. */
async function alertsFor(phone: Phone, choice: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').tap();
  await text(phone, 'Alerts').scrollIntoViewIfNeeded();
  await text(phone, 'Alerts').tap();
  await text(phone, choice).last().scrollIntoViewIfNeeded();
  await text(phone, choice).last().tap();
  await wait(1);
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}

test('typing an @ offers the members, and a mention reaches a phone where Haydn is closed', async ({ phones: { alice, bob } }) => {
  home(bob);
  await wait(3);
  await send(alice, `Nobody in particular ${tag}`);
  await wait(6);
  expect(notifications(bob)).not.toContain('in a Space');

  await composer(alice).tap();
  adb(alice, 'shell', "input text '@bo'");
  await expect(alice.screen.getByLabel('People to mention')).toBeVisible();
  await text(alice, 'Bob').last().tap();
  await expect.poll(() => composer(alice).getText()).toContain('@Bob ');
  adb(alice, 'shell', `input text 'look${tag}'`);
  await alice.screen.getByLabel('Send message').tap();
  await expect.poll(() => notifications(bob), { timeout: 20_000 }).toContain('Somebody mentioned you in a Space');

  await bob.launchApp(APP);
  await expect(text(bob, `@Bob look${tag}`)).toBeVisible();
  await expect.poll(() => notifications(bob)).not.toContain('in a Space');
});

test('an answer alerts too, also on a locked phone', async ({ phones: { alice, bob } }) => {
  await send(bob, `Question ${tag}`);
  await openActions(alice, `Question ${tag}`);
  await alice.screen.getByLabel('Reply to message').tap();
  await composer(alice).fill(`Answer ${tag}`);
  lock(bob);
  await wait(4);
  await alice.screen.getByLabel('Send message').tap();
  await expect.poll(() => notifications(bob), { timeout: 30_000 }).toContain('Somebody mentioned you in a Space');
  await unlock(bob);
  await bob.launchApp(APP);
  await expect(text(bob, `Answer ${tag}`)).toBeVisible();
});

test('a Space can alert for every post, or for nothing', async ({ phones: { alice, bob } }) => {
  await alertsFor(bob, 'All posts');
  home(bob);
  await wait(3);
  await send(alice, `For everybody ${tag}`);
  await expect.poll(() => notifications(bob), { timeout: 20_000 }).toContain('There are new posts in a Space');
  await bob.launchApp(APP);
  await alertsFor(bob, 'Nothing');
  home(bob);
  await wait(3);
  await send(alice, `@Bob quiet ${tag}`);
  await wait(8);
  expect(notifications(bob)).not.toContain('in a Space');
  await bob.launchApp(APP);
  await alertsFor(bob, 'Only mentions and replies');
});

test('unread mentions are counted apart from other posts', async ({ phones: { alice, bob } }) => {
  await openChannel(bob, 'announcements');
  await openTab(bob, 'Chats');
  await send(alice, `One ${tag}`);
  await send(alice, `Two for @Bob ${tag}`);
  await openTab(bob, 'Spaces');
  await expect(bob.screen.getByLabel('2 unread, 1 for you')).toBeVisible();
  await openChannel(bob, 'general');
  await expect(text(bob, `Two for @Bob ${tag}`)).toBeVisible();
  await bob.screen.getByLabel('Show channels or swipe right').tap();
  await expect(bob.screen.getByLabel('for you', { exact: false })).not.toBeVisible();
});
