import { writeFileSync } from 'node:fs';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, allow, arrivesBelow, notifications, openActions, openChat, openTab, pushFixture, send, tapAction, sendNewestPhoto, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-4);

test.beforeAll(({ phones: { alice, bob } }) => {
  // Otherwise Android asks in the middle of a test.
  allow(alice);
  allow(bob);
});

test.beforeEach(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) if (!inFront(phone)) await phone.launchApp(APP);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
});

const top = (phone: Phone) => adb(phone, 'shell', 'dumpsys activity activities | grep -m1 topResumedActivity || true');
const inFront = (phone: Phone) => top(phone).includes(APP);
const composer = (phone: Phone) => phone.screen.getByRole('textfield').last();

/** Holds a chat in the list and chooses something there. */
async function choose(phone: Phone, chat: string, option: string) {
  await openTab(phone, 'Chats');
  await expect.poll(async () => {
    if (!(await text(phone, option).isVisible())) await text(phone, chat).first().longPress();
    return text(phone, option).isVisible();
  }, { timeout: 15_000 }).toBe(true);
  await text(phone, option).tap();
}

test('marks in a message change how it looks, and a link opens', async ({ phones: { alice, bob } }) => {
  await send(alice, `This is **bold ${tag}** and \`code\``);
  await expect(text(bob, `This is bold ${tag} and code`)).toBeVisible();
  await send(alice, `http://10.0.2.2:8787/health?${tag}`);
  const link = text(bob, `http://10.0.2.2:8787/health?${tag}`);
  await expect(link).toBeVisible();
  // Holding it still opens the bar.
  await openActions(bob, `http://10.0.2.2:8787/health?${tag}`);
  await bob.screen.getByLabel('Copy text').tap();
  await expect(bob.screen.getByLabel('Copy text')).not.toBeVisible();
  await expect.poll(async () => {
    // The time is below the link in the same bubble, so this taps the first line.
    if (!inFront(bob)) return false;
    const box = (await link.boundingBox())!;
    adb(bob, 'shell', `input tap ${Math.round(box.x + box.width / 3)} ${Math.round(box.y + box.height * 0.35)}`);
    await new Promise((next) => setTimeout(next, 1_500));
    return inFront(bob);
  }, { timeout: 20_000 }).toBe(false);
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await bob.launchApp(APP);
});

test('the text of a message can be copied', async ({ phones: { alice, bob } }) => {
  await send(alice, `Copy me ${tag}`);
  await openActions(bob, `Copy me ${tag}`);
  await tapAction(bob, 'Copy text');
  // Its preview is on top of the app, where the test tool can't look, so this is for the eye: it must not show the text.
  await new Promise((next) => setTimeout(next, 1_200));
  writeFileSync(test.info().outputPath('copied.png'), await bob.screen.screenshot());
  // Android shows what was copied above the composer for some seconds.
  await new Promise((next) => setTimeout(next, 8_000));
  await composer(bob).tap();
  adb(bob, 'shell', 'input keyevent KEYCODE_PASTE');
  await expect.poll(() => composer(bob).getText()).toContain(`Copy me ${tag}`);
  await composer(bob).fill('');
});

test('a message and a photo can be forwarded', async ({ phones: { alice, bob } }) => {
  await send(alice, `Pass on ${tag}`);
  await openActions(bob, `Pass on ${tag}`);
  await tapAction(bob, 'Forward message');
  await expect(text(bob, 'Forward to')).toBeVisible();
  await text(bob, 'Alice').last().tap();
  await text(bob, 'Forward').last().tap();
  await expect.poll(() => text(alice, `Pass on ${tag}`).count(), { timeout: 30_000 }).toBe(2);

  pushFixture(alice, 'photo.png', '/sdcard/Pictures/haydn-forward.png');
  const photos = (phone: Phone) => phone.screen.getByLabel('Photo', { exact: true });
  await send(alice, `Before the photo ${tag}`);
  await expect(text(bob, `Before the photo ${tag}`)).toBeVisible();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').first().tap();
  await sendNewestPhoto(alice, 'haydn-forward.png');
  await arrivesBelow(bob, photos(bob), `Before the photo ${tag}`, 40_000);
  // Alice has her own photo above this, and the one that comes back below it.
  await send(bob, `Sending it back ${tag}`);
  await expect(text(alice, `Sending it back ${tag}`)).toBeVisible();
  await expect.poll(async () => {
    if (!(await text(bob, '😂').isVisible())) await photos(bob).last().longPress();
    return text(bob, '😂').isVisible();
  }, { timeout: 15_000 }).toBe(true);
  await tapAction(bob, 'Forward message');
  await text(bob, 'Alice').last().tap();
  await text(bob, 'Forward').last().tap();
  await arrivesBelow(alice, photos(alice), `Sending it back ${tag}`, 40_000);
});

test('another app can share into a chat', async ({ phones: { alice, bob } }) => {
  await openTab(bob, 'Chats');
  adb(bob, 'shell', `am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT 'Shared ${tag}' ${APP}/.MainActivity`);
  await expect(text(bob, 'Send to')).toBeVisible();
  await text(bob, 'Alice').last().tap();
  await text(bob, 'Continue').tap();
  // It waits in the composer, so nothing goes out by a slip.
  await expect.poll(() => composer(bob).getText(), { timeout: 15_000 }).toContain(`Shared ${tag}`);
  await expect(text(alice, `Shared ${tag}`)).not.toBeVisible();
  await bob.screen.getByLabel('Send message').tap();
  await expect(text(alice, `Shared ${tag}`)).toBeVisible();
});

test('a chat can be pinned, marked as unread and read again', async ({ phones: { bob } }) => {
  await choose(bob, 'Alice', 'Pin to the top');
  await expect(text(bob, 'Pinned')).toBeVisible();
  await choose(bob, 'Alice', 'Mark as unread');
  await expect(bob.screen.getByLabel('Marked as unread')).toBeVisible();
  await choose(bob, 'Alice', 'Mark as read');
  await expect(bob.screen.getByLabel('Marked as unread')).not.toBeVisible();
  await choose(bob, 'Alice', 'Mark as unread');
  await openChat(bob, 'Alice');
  await openTab(bob, 'Chats');
  await expect(bob.screen.getByLabel('Marked as unread')).not.toBeVisible();
  await choose(bob, 'Alice', 'Unpin');
  await expect(text(bob, 'Pinned')).not.toBeVisible();
});

test('a muted chat counts messages but does not alert', async ({ phones: { alice, bob } }) => {
  await choose(bob, 'Alice', 'Mute');
  await expect(bob.screen.getByLabel('Muted')).toBeVisible();
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await send(alice, `Quiet ${tag}`);
  // Long enough for the check in the background.
  await new Promise((next) => setTimeout(next, 12_000));
  expect(notifications(bob)).not.toContain('new messages');
  await bob.launchApp(APP);
  await expect(text(bob, /unread message/)).toBeVisible();
  await choose(bob, 'Alice', 'Unmute');
  await expect(bob.screen.getByLabel('Muted')).not.toBeVisible();
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await send(alice, `Loud ${tag}`);
  await expect.poll(() => notifications(bob), { timeout: 30_000 }).toContain('new messages');
  // Other tests look for unread messages.
  await bob.launchApp(APP);
  await openChat(bob, 'Alice');
  await expect(text(bob, `Loud ${tag}`)).toBeVisible();
});
