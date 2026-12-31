import { APP, expect, test } from './support/phones';
import { adb, closeSpaceSheet, openChat, openClub, openTab, rowInSheet, send, text } from './support/haydn';
import { choosePicture, expectPhoto, lowest, openPictures } from './support/picture';

// Needs the chat between Alice and Bob from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts.
const tag = Date.now().toString(36).slice(-4);
test.describe.configure({ mode: 'serial' });

test('a contact sees my picture, also after a restart, until I remove it', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  const title = () => text(bob, 'Alice').first();
  // One may be left from an earlier run.
  await openPictures(alice);
  if (await text(alice, 'Remove picture').isVisible()) {
    await text(alice, 'Remove picture').tap();
    await expect(text(alice, 'Picture removed.')).toBeVisible();
  }
  await alice.screen.getByLabel('Close settings').tap();
  await expectPhoto(bob, title, false);
  await choosePicture(alice);
  await expectPhoto(bob, title, true);
  await expect(text(bob, /is now called/)).not.toBeVisible();
  adb(bob, 'shell', 'am', 'force-stop', APP);
  await bob.launchApp(APP);
  await openChat(bob, 'Alice');
  await expectPhoto(bob, title, true);
  // Also while she calls.
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await alice.screen.getByLabel('Audio call').tap();
  await expect(text(bob, 'Incoming call')).toBeVisible();
  await expectPhoto(bob, () => text(bob, 'Incoming call'), true);
  await bob.screen.getByLabel('Decline call').tap();
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
  await alice.screen.getByLabel('Back to chats').first().tap();

  await openPictures(alice);
  await text(alice, 'Remove picture').tap();
  await expect(text(alice, 'Picture removed.')).toBeVisible();
  await alice.screen.getByLabel('Close settings').tap();
  await expectPhoto(bob, title, false);
});

test('a Space only shows my picture if I want that', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await choosePicture(alice);
  for (const phone of [alice, bob]) await openClub(phone);
  // Somebody else in between, so that the next message shows who wrote it.
  await send(bob, `Hello ${tag}`);
  await send(alice, `Here I am ${tag}`);
  await expect(text(bob, `Here I am ${tag}`)).toBeVisible();
  const author = () => lowest(bob, 'Alice');
  await expectPhoto(bob, author, false);

  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Space info and members').tap();
  await (await rowInSheet(alice, 'Show my profile picture here')).tap();
  // The sheet stays open while it saves.
  await closeSpaceSheet(alice);
  // Android 15 doesn't tell the test tool about switches. Her own messages show it too, once it is saved.
  await expectPhoto(alice, () => lowest(alice, 'Alice'), true);
  // Bob's phone asks again when he opens the Space.
  adb(bob, 'shell', 'am', 'force-stop', APP);
  await bob.launchApp(APP);
  await openClub(bob);
  await expectPhoto(bob, author, true);
});
