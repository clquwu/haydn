import { APP, expect, test, type Phone } from './support/phones';
import { adb, arrivesBelow, openChat, pushFixture, send, sendNewestPhoto, settingsRow, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-4);
const field = (phone: Phone) => phone.screen.getByRole('textfield').last();
const photo = (phone: Phone) => phone.screen.getByLabel('Photo', { exact: true });

test.beforeEach(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) await phone.launchApp(APP);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
});

test('a photo comes with the words that were written with it', async ({ phones: { alice, bob } }) => {
  await send(alice, `Before it ${tag}`);
  await expect(text(bob, `Before it ${tag}`)).toBeVisible();
  pushFixture(alice, 'photo.png', `/sdcard/Pictures/words-${tag}.png`);
  await field(alice).tap();
  await field(alice).fill(`Look at this ${tag}`);
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await sendNewestPhoto(alice);
  await arrivesBelow(bob, photo(bob), `Before it ${tag}`);
  for (const phone of [alice, bob]) await expect(text(phone, `Look at this ${tag}`)).toHaveCount(1);
  // One message: the words are below the photo in the same bubble.
  const [words, picture] = [await text(bob, `Look at this ${tag}`).boundingBox(), await photo(bob).last().boundingBox()];
  expect(words!.y).toBeGreaterThan(picture!.y);
  expect(await field(alice).getText()).not.toContain('Look at this');
});

test('several photos go at once, and one can be taken back before', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await send(alice, `Three now ${tag}`);
  await expect(text(bob, `Three now ${tag}`)).toBeVisible();
  for (const n of [1, 2, 3]) pushFixture(alice, 'photo.png', `/sdcard/Pictures/many${n}-${tag}.png`);
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  const newest = text(alice, /^((Photo|GIF|Animated).* taken on|many\d)/i);
  await expect(newest.first()).toBeVisible();
  // The file list of an older Android takes the first one at once, unless it is held.
  if (Number(adb(alice, 'shell', 'getprop ro.build.version.sdk')) < 33) await newest.nth(0).longPress();
  else await newest.nth(0).tap();
  for (const n of [1, 2]) await newest.nth(n).tap();
  // There, "Done" belongs to the arrow that goes back.
  await text(alice, Number(adb(alice, 'shell', 'getprop ro.build.version.sdk')) < 33 ? /^Open$/i : /^(Add|Done)( \(\d+\))?$/).tap();
  await expect(alice.screen.getByLabel('Photo 3 of 3')).toBeVisible();
  await alice.screen.getByLabel('Remove photo 2').tap();
  await expect(alice.screen.getByLabel('Photo 2 of 2')).toBeVisible();
  await alice.screen.getByLabel('Send message').tap();
  await expect(alice.screen.getByLabel('Photo 1 of 2')).not.toBeVisible({ timeout: 40_000 });
  // Two arrive, below the message.
  await expect.poll(async () => {
    const above = (await text(bob, `Three now ${tag}`).boundingBox())?.y ?? 0;
    const boxes = await Promise.all((await photo(bob).all()).map((one) => one.boundingBox()));
    return boxes.filter((box) => box && box.y > above).length;
  }, { timeout: 40_000 }).toBe(2);
});

test('the other phone shows that somebody writes, and stops when the message is there', async ({ phones: { alice, bob } }) => {
  // They only tell somebody who was here a moment ago.
  await send(bob, `I am here ${tag}`);
  await expect(text(alice, `I am here ${tag}`)).toBeVisible();
  await field(alice).tap();
  await field(alice).fill(`Wait a moment ${tag}`);
  await expect(text(bob, 'Writing…')).toBeVisible({ timeout: 10_000 });
  await alice.screen.getByLabel('Send message').tap();
  await expect(text(bob, `Wait a moment ${tag}`)).toBeVisible();
  await expect(text(bob, 'Writing…')).not.toBeVisible();

  // Turned off, nobody hears it.
  await settingsRow(alice, 'Typing indicator').then((row) => row.tap());
  await openChat(alice, 'Bob');
  await field(alice).tap();
  await field(alice).fill(`Quietly ${tag}`);
  await new Promise((done) => setTimeout(done, 6_000));
  await expect(text(bob, 'Writing…')).not.toBeVisible();
  await field(alice).fill('');
  await settingsRow(alice, 'Typing indicator').then((row) => row.tap());
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
});
