import { APP, expect, test, type Phone } from './support/phones';
import { adb, allow, lock, notifications, openChat, openTab, send, settingsRow, text, unlock } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-4);
const shade = (phone: Phone, open: boolean) => adb(phone, 'shell', `cmd statusbar ${open ? 'expand-notifications' : 'collapse'}`);
const home = (phone: Phone) => adb(phone, 'shell', 'input keyevent KEYCODE_HOME');

test.beforeEach(async ({ phones: { alice, bob } }) => {
  allow(bob);
  for (const phone of [alice, bob]) await phone.launchApp(APP);
  await openChat(alice, 'Bob');
  await openTab(bob, 'Chats');
  home(bob);
});

test.afterEach(({ phones: { bob } }) => shade(bob, false));

/** Buttons of an alert only show once it is unfolded. */
async function unfold(bob: Phone, button: string) {
  shade(bob, true);
  await expect.poll(async () => {
    if (await text(bob, button).isVisible()) return true;
    const more = bob.screen.getByLabel('Expand');
    if (await more.first().isVisible()) await more.first().tap();
    return text(bob, button).isVisible();
  }, { timeout: 20_000 }).toBe(true);
}

test('a message can be answered from its alert', async ({ phones: { alice, bob } }) => {
  await send(alice, `Coming today? ${tag}`);
  await unfold(bob, 'Answer');
  await expect(text(bob, `Coming today? ${tag}`)).toBeVisible();
  await text(bob, 'Answer').tap();
  // Typing right away loses letters while the keyboard still opens.
  adb(bob, 'shell', `sleep 2; input text Yes_at_noon_${tag}`);
  await bob.screen.getByLabel('Send').tap();
  await expect(text(alice, `Yes_at_noon_${tag}`)).toBeVisible({ timeout: 20_000 });
  await expect.poll(() => notifications(bob)).not.toContain(`Coming today`);
  // It counts as read here too.
  shade(bob, false);
  await bob.launchApp(APP);
  await openTab(bob, 'Chats');
  await expect(text(bob, 'Unread 0')).toBeVisible();
  await openChat(bob, 'Alice');
  await expect(text(bob, `Yes_at_noon_${tag}`).last()).toBeVisible();
});

test('one is marked as read, and a tap on another opens its chat', async ({ phones: { alice, bob } }) => {
  await send(alice, `Read this ${tag}`);
  await unfold(bob, 'Mark as read');
  await text(bob, 'Mark as read').tap();
  await expect(text(bob, `Read this ${tag}`)).not.toBeVisible();
  shade(bob, false);
  await expect(text(alice, /^Read/).last()).toBeVisible({ timeout: 20_000 });

  await send(alice, `Open me ${tag}`);
  shade(bob, true);
  await text(bob, `Open me ${tag}`).first().tap({ timeout: 20_000 });
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
  await expect(text(bob, `Open me ${tag}`).last()).toBeVisible();
});

test('a locked phone shows nothing of it, and neither does one that is told not to', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  lock(bob);
  try {
    await new Promise((done) => setTimeout(done, 3_000));
    await send(alice, `Secret one ${tag}`);
    await expect.poll(() => notifications(bob), { timeout: 40_000 }).toContain('You may have new messages');
    expect(notifications(bob)).not.toMatch(/Secret one|Alice/);
  } finally {
    await unlock(bob);
  }
  await bob.launchApp(APP);
  await settingsRow(bob, 'Messages in alerts').then((row) => row.tap());
  adb(bob, 'shell', 'input keyevent KEYCODE_BACK');
  home(bob);
  await send(alice, `Secret two ${tag}`);
  await expect.poll(() => notifications(bob), { timeout: 40_000 }).toContain('You may have new messages');
  expect(notifications(bob)).not.toMatch(/Secret two|Alice/);
  await bob.launchApp(APP);
  await settingsRow(bob, 'Messages in alerts').then((row) => row.tap());
  adb(bob, 'shell', 'input keyevent KEYCODE_BACK');
});
