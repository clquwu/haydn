import { expect, test, type Phone } from './support/phones';
import { adb, arrivesBelow, openActions, openChat, openFiles, pushFixture, send, sendNewestPhoto, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
test.beforeEach(async ({ phones: { alice, bob } }) => { await openChat(alice, 'Bob'); await openChat(bob, 'Alice'); });

/** Drags the thing over the screen by `dx` pixels. */
async function drag(phone: Phone, what: ReturnType<typeof text>, dx: number) {
  const box = (await what.boundingBox())!;
  const [x, y] = [Math.round(box.x + box.width / 2), Math.round(box.y + box.height / 2)];
  adb(phone, 'shell', `input swipe ${x} ${y} ${x + dx} ${y} 500`);
  await wait(1);
}

test('photos, files and voice notes can be answered and reacted to', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  const answer = async (what: ReturnType<typeof text>, line: string, emoji: string) => {
    const bar = bob.screen.getByLabel('Reply to message');
    const open = async () => expect.poll(async () => {
      if (!(await bar.isVisible())) await what.longPress();
      return bar.isVisible();
    }, { timeout: 20_000 }).toBe(true);
    await open();
    await text(bob, emoji).tap();
    await expect(text(alice, new RegExp(`^${emoji}`)).last()).toBeVisible();
    await open();
    await bob.screen.getByLabel('Reply to message').tap();
    await send(bob, line);
    await bob.screen.keyboard.hide();
    await expect(text(alice, line)).toBeVisible();
    await expect(alice.screen.getByLabel('Replying to').last()).toBeVisible();
  };
  await send(alice, `Photo now ${tag}`);
  await alice.screen.keyboard.hide();
  pushFixture(alice, 'photo.png', `/sdcard/Pictures/reply-${tag}.png`);
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await sendNewestPhoto(alice);
  const photo = bob.screen.getByLabel('Photo', { exact: true });
  await arrivesBelow(bob, photo, `Photo now ${tag}`);
  await answer(photo.last(), `Nice photo ${tag}`, '❤️');

  pushFixture(alice, 'notes.txt', `/sdcard/Download/answer-${tag}.txt`);
  await alice.screen.getByLabel('Attach photo or file').tap();
  await openFiles(alice);
  await text(alice, `answer-${tag}.txt`).first().tap();
  await text(alice, 'Send').last().tap();
  await expect(text(bob, `answer-${tag}.txt`)).toBeVisible();
  await answer(text(bob, `answer-${tag}.txt`).last(), `Read it ${tag}`, '😂');

  await send(alice, `Voice now ${tag}`);
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Record a voice note').tap();
  // It can be stopped for a moment, and heard before it goes out.
  await expect(text(alice, /^Recording · ([2-9]|\d\d)s/)).toBeVisible({ timeout: 20_000 });
  await alice.screen.getByLabel('Pause recording').tap();
  await wait(2);
  await alice.screen.getByLabel('Resume recording').tap();
  await wait(2);
  await alice.screen.getByLabel('Review recording').tap();
  await alice.screen.getByLabel('Play preview').tap();
  await alice.screen.getByLabel('Pause preview').tap();
  await alice.screen.getByLabel('Send voice note').tap();
  await arrivesBelow(bob, bob.screen.getByLabel('Play voice note'), `Voice now ${tag}`);
  await answer(text(bob, /^0:0\d$/).last(), `Heard it ${tag}`, '😮');
});

test('a reaction can be changed and taken back, and both people can have one', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  // The first four emoji are in view on every phone. The others scroll. No other message here has a 👍.
  const line = `React here ${tag}`;
  await send(alice, line);
  await expect(text(bob, line)).toBeVisible();
  await openActions(bob, line);
  await text(bob, '❤️').tap();
  await expect(text(alice, /^❤️/).last()).toBeVisible();
  await openActions(bob, line);
  await text(bob, '👍').tap();
  await expect(text(alice, /^👍/).last()).toBeVisible();
  await openActions(alice, line);
  await text(alice, '😂').tap();
  await expect(text(bob, /^😂/).last()).toBeVisible();
  await expect(text(alice, /^👍/).last()).toBeVisible();
  await openActions(bob, line);
  // The one in the bar, not the one below the message.
  const bar = (await bob.screen.getByLabel('Reply to message').boundingBox())!;
  for (let i = await text(bob, '👍').count() - 1; i >= 0; i--) {
    const box = await text(bob, '👍').nth(i).boundingBox();
    if (box && Math.abs(box.y + box.height / 2 - bar.y - bar.height / 2) < 20) { await text(bob, '👍').nth(i).tap(); break; }
  }
  await wait(4);
  await expect(text(alice, /^👍/)).not.toBeVisible();
  await expect(text(alice, /^😂/).last()).toBeVisible();
});

test('swiping a message starts a reply, which can be cancelled', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  const line = `Swipe me ${tag}`;
  await send(alice, line);
  await expect(text(bob, line)).toBeVisible();
  await wait(1);
  await drag(bob, text(bob, line).last(), 350);
  await expect(text(bob, new RegExp(`^Replying to: Swipe me ${tag}`))).toBeVisible();
  await text(bob, 'Cancel').tap();
  await expect(text(bob, /^Replying to: /)).not.toBeVisible();
  await drag(bob, text(bob, line).last(), 350);
  await send(bob, `Swiped ${tag}`);
  await expect(text(alice, `Swiped ${tag}`)).toBeVisible();
  await expect(alice.screen.getByLabel('Replying to').last()).toBeVisible();
});

for (const [name, line] of [
  ['Arabic', 'مرحبا كيف حالك اليوم'], ['Hebrew with English', 'שלום Haydn מה נשמע'], ['Japanese and emoji', 'こんにちは 👨‍👩‍👧‍👦🏳️‍🌈👍🏽'],
  ['one very long word', 'Donaudampfschifffahrt'.repeat(30)], ['many lines', Array.from({ length: 40 }, (_, i) => `Line number ${i + 1}`).join(' ')],
] as const) test(`a message with ${name} arrives as it was written`, async ({ phones: { alice, bob } }) => {
  test.setTimeout(90_000);
  await send(alice, `${line} ${tag}`);
  await expect(text(bob, `${line} ${tag}`)).toBeVisible();
  await bob.screen.keyboard.hide();
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
});
