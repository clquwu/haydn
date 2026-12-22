import { expect, test, type Phone } from './support/phones';
import { adb, openActions, openChat, pushFixture, send, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
test.beforeEach(async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
});

test('reply and reaction reach the other phone', async ({ phones: { alice, bob } }) => {
  await send(alice, 'React to this');
  await openActions(bob, 'React to this');
  await text(bob, '👍').tap();
  await expect(text(alice, /👍/)).toBeVisible();
  await openActions(bob, 'React to this');
  await bob.screen.getByLabel('Reply to message').tap();
  await send(bob, 'Replying now');
  await expect(text(alice, 'Replying now')).toBeVisible();
  await expect(alice.screen.getByLabel('Replying to').last()).toBeVisible();
});

test('the newest message stays above the keyboard', async ({ phones: { alice } }) => {
  await alice.screen.keyboard.hide();
  await send(alice, 'Above the keyboard');
  expect(await alice.screen.keyboard.isVisible()).toBe(true);
  const message = (await text(alice, 'Above the keyboard').boundingBox())!;
  const composer = (await alice.screen.getByLabel('Attach photo or file').boundingBox())!;
  expect(message.y + message.height).toBeLessThanOrEqual(composer.y);
});

test('a photo and a file can be sent and saved', async ({ phones: { alice, bob } }) => {
  pushFixture(alice, 'photo.png', '/sdcard/Pictures/haydn-photo.png');
  pushFixture(alice, 'notes.txt', '/sdcard/Download/haydn-notes.txt');

  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await text(alice, /^Photo taken on/).first().tap();
  await expect(text(alice, 'Send photo?')).toBeVisible();
  await text(alice, 'Send').tap();
  await expect(bob.screen.getByLabel('Photo', { exact: true }).last()).toBeVisible();

  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'File').tap();
  await text(alice, 'haydn-notes.txt').first().tap();
  await expect(text(alice, 'Send file?')).toBeVisible();
  await text(alice, 'Send').tap();
  await expect(text(bob, 'haydn-notes.txt').last()).toBeVisible();

  await openActions(bob, 'haydn-notes.txt');
  await bob.screen.getByLabel('Save file').tap();
  await text(bob, /^save$/i).tap();
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
  await expect.poll(() => savedText(bob)).toContain('Haydn two-phone test file');
});

test('a voice note can be recorded, played and sped up', async ({ phones: { alice, bob } }) => {
  await alice.screen.getByLabel('Record a voice note').tap();
  await expect(text(alice, /^Recording · ([89]|\d\d)s/)).toBeVisible({ timeout: 20_000 });
  await alice.screen.getByLabel('Send voice note').tap();
  await expect(bob.screen.getByLabel('Play voice note').last()).toBeVisible();
  await bob.screen.getByLabel('Play voice note').last().tap();
  await expect(bob.screen.getByLabel('Pause voice note')).toBeVisible();
  await bob.screen.getByLabel('Speed 1x').tap();
  await expect(bob.screen.getByLabel('Speed 1.5x')).toBeVisible();
  await bob.screen.getByLabel('Speed 1.5x').tap();
  await expect(bob.screen.getByLabel('Speed 2x')).toBeVisible();
});

const savedText = (phone: Phone) => adb(phone, 'shell', 'cat /sdcard/Download/haydn-notes*.txt');
