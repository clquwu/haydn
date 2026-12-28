import { APP, expect, test } from './support/phones';
import { adb, openActions, openChat, openTab, pushFixture, send, sendNewestPhoto, tapAction, text } from './support/haydn';

// Needs the accounts from 1-*.test.ts.
const tag = Date.now().toString(36).slice(-4);

test('notes to self are kept, can be changed, and nobody can be called', async ({ phones: { alice } }) => {
  test.setTimeout(180_000);
  await alice.launchApp(APP);
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Note to self').tap();
  await expect(text(alice, 'Only for you')).toBeVisible();
  await expect(alice.screen.getByLabel('Audio call')).not.toBeVisible();
  await send(alice, `Buy milk ${tag}`);
  await expect(text(alice, `Buy milk ${tag}`)).toBeVisible();
  pushFixture(alice, 'photo.png', `/sdcard/Pictures/note-${tag}.png`);
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await sendNewestPhoto(alice);
  const photo = alice.screen.getByLabel('Photo', { exact: true });
  await expect(photo.last()).toBeVisible();

  await alice.terminateApp(APP);
  await alice.launchApp(APP);
  await openChat(alice, 'Note to self');
  await expect(text(alice, `Buy milk ${tag}`)).toBeVisible();
  await expect(photo.last()).toBeVisible();
  await openActions(alice, `Buy milk ${tag}`);
  await text(alice, '👍').tap();
  await expect(text(alice, /👍/)).toBeVisible();
  await openActions(alice, `Buy milk ${tag}`);
  await tapAction(alice, 'Delete message');
  await expect(text(alice, 'Delete this note?')).toBeVisible();
  await text(alice, 'Delete').last().tap();
  await expect(text(alice, `Buy milk ${tag}`)).not.toBeVisible();
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
});
