import { APP, expect, test, type Phone } from './support/phones';
import { adb, enterPin, fill, openChat, openTab, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

async function turn(phone: Phone, sideways: boolean) {
  adb(phone, 'shell', `settings put system accelerometer_rotation 0; settings put system user_rotation ${sideways ? 1 : 0}`);
  await wait(1.5);
}
/** Turns the phone and back. `what` has to be there afterwards. */
async function stays(phone: Phone, what: ReturnType<typeof text>) {
  await expect(what).toBeVisible();
  await turn(phone, true);
  await turn(phone, false);
  await expect(what).toBeVisible();
}
async function toggleLock(phone: Phone) {
  await openTab(phone, 'You');
  const row = text(phone, 'Screen lock for Haydn').first();
  for (let i = 0; i < 8 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  await row.tap();
  await wait(2);
  await enterPin(phone, () => row.isVisible());
}

test.afterEach(async ({ phones: { alice } }) => { await turn(alice, false); });

test('sheets stay open while the phone is turned', async ({ phones: { alice } }) => {
  test.setTimeout(200_000);
  const back = async () => { adb(alice, 'shell', 'input keyevent KEYCODE_BACK'); await wait(1); };
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  // An invite from an earlier test may still be open.
  await stays(alice, text(alice, 'Create one-time invite').or(text(alice, 'Copy link')).first());
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), `Turned ${tag}`);
  await alice.screen.keyboard.hide();
  await stays(alice, text(alice, `Turned ${tag}`).first());
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await stays(alice, text(alice, 'File'));
  await back();
  await alice.screen.getByLabel('GIFs').tap();
  await stays(alice, text(alice, 'Trending').first());
  await back();
  await openTab(alice, 'You');
  await text(alice, 'Display name').first().tap();
  await stays(alice, alice.screen.getByRole('textfield').last());
  await openTab(alice, 'Spaces');
  const channels = alice.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await alice.screen.getByLabel('Space info and members').first().tap();
  await text(alice, 'Members').first().tap();
  await stays(alice, text(alice, 'Bob').first());
  await back();
});

test('a voice channel goes on while the phone is turned', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    const channels = phone.screen.getByLabel('Show channels or swipe right');
    if (await channels.isVisible()) await channels.tap();
    await text(phone, 'town-hall').first().tap();
    await expect(text(phone, 'Voice connected')).toBeVisible();
  }
  await stays(alice, text(alice, 'Voice connected'));
  await wait(8);
  await expect(text(bob, /1 peer/)).toBeVisible();
  for (const phone of [alice, bob]) await phone.screen.getByLabel('Leave voice channel').tap();
});

test('unsent text is gone once Haydn has locked itself', async ({ phones: { alice } }) => {
  test.setTimeout(200_000);
  await toggleLock(alice);
  try {
    await openTab(alice, 'Chats');
    await openChat(alice, 'Bob');
    const composer = alice.screen.getByRole('textfield').last();
    await fill(composer, `Unsent ${tag}`);
    // Not after a short look at something else.
    adb(alice, 'shell', 'input keyevent KEYCODE_HOME');
    await wait(5);
    adb(alice, 'shell', `am start -n ${APP}/.MainActivity`);
    await expect.poll(() => composer.getText()).toContain(`Unsent ${tag}`);
    adb(alice, 'shell', 'input keyevent KEYCODE_HOME');
    await wait(35);
    adb(alice, 'shell', `am start -n ${APP}/.MainActivity`);
    await enterPin(alice, async () => await alice.screen.getByLabel('New chat').isVisible() || await alice.screen.getByLabel('Attach photo or file').isVisible());
    await openChat(alice, 'Bob');
    await expect(text(alice, `Unsent ${tag}`)).not.toBeVisible();
  } finally {
    await toggleLock(alice);
  }
});
