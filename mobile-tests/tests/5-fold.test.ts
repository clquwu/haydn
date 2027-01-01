import { talks } from './support/calls';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, openChannel, openChat, openTab, send, text } from './support/haydn';

// Needs 1-chat.test.ts and 4-groups-spaces.test.ts. A foldable phone changes its screen while the app goes on.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const running = (phone: Phone) => adb(phone, 'shell', 'pidof', APP).trim();
const open = (phone: Phone) => adb(phone, 'shell', 'wm size 2208x1840; wm density 420');
const folded = (phone: Phone) => adb(phone, 'shell', 'wm size 1080x2092; wm density 420');
const normal = (phone: Phone) => adb(phone, 'shell', 'wm size reset; wm density reset');
test.afterAll(({ phones: { alice } }) => { normal(alice); });

/** Opens and folds it twice, and looks at the same things each time. */
async function fold(phone: Phone, look: (how: string) => Promise<void>) {
  const before = running(phone);
  try {
    for (const [how, change] of [['open', open], ['folded', folded], ['open again', open], ['folded again', folded]] as const) {
      change(phone);
      await wait(2);
      await look(how);
    }
  } finally {
    normal(phone);
    await wait(2);
  }
  expect(running(phone)).toBe(before);
}

test('unsent text and the open chat stay when the phone is folded', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await fill(alice.screen.getByRole('textfield').last(), `Not sent yet ${tag}`);
  await fold(alice, async () => {
    await expect.poll(async () => alice.screen.getByRole('textfield').last().getText(), { timeout: 10_000 }).toContain(`Not sent yet ${tag}`);
    await alice.screen.keyboard.hide();
    await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
    await expect(alice.screen.getByLabel('Send message')).toBeVisible();
  });
  await alice.screen.getByLabel('Send message').tap();
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await expect(text(bob, `Not sent yet ${tag}`)).toBeVisible();
});

test('a video call goes on when the phone is folded', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  for (const phone of [alice, bob]) await phone.screen.keyboard.hide();
  await alice.screen.getByLabel('Video call').tap();
  await bob.screen.getByLabel('Answer with video').tap({ timeout: 45_000 });
  for (const phone of [alice, bob]) await talks(phone, 45_000);
  await fold(alice, async () => {
    for (const label of ['End call', 'Turn video off', 'Mute microphone']) await expect(alice.screen.getByLabel(label)).toBeVisible();
    for (const phone of [alice, bob]) await talks(phone);
  });
  await alice.screen.getByLabel('End call').tap();
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
});

test('a voice note is still being recorded when the phone is folded', async ({ phones: { alice } }) => {
  test.setTimeout(240_000);
  await alice.screen.getByLabel('Record a voice note').tap();
  await fold(alice, async () => { await expect(text(alice, /^Recording · \d+s$/)).toBeVisible(); });
  await alice.screen.getByLabel('Discard voice note').tap();
  await expect(alice.screen.getByLabel('Record a voice note')).toBeVisible();
});

test('a Space, its channel and an open sheet stay when the phone is folded', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(alice, 'Spaces');
  await openChannel(alice, 'general');
  await fold(alice, async () => { await expect(text(alice, 'Message #general')).toBeVisible(); });
  await send(alice, `After folding ${tag}`);
  await openTab(bob, 'Spaces');
  await openChannel(bob, 'general');
  await expect(text(bob, `After folding ${tag}`)).toBeVisible();
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Space info and members').tap();
  await expect(text(alice, 'Members').first()).toBeVisible();
  // Unfolded (2208x1840) is shorter, so check the sheet header stays open across every fold.
  await fold(alice, async () => { await expect(text(alice, 'Space info').first()).toBeVisible(); });
  await expect(text(alice, 'Members').first()).toBeVisible();
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
});
