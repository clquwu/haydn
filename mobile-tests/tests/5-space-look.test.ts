import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, openChannel, openTab, pushFixture, tapNewestPhoto, text } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, which Alice owns and Bob has joined.
const tag = Date.now().toString(36).slice(-4);
test.describe.configure({ mode: 'serial' });

async function tap(phone: Phone, label: string | RegExp, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  await found.scrollIntoViewIfNeeded();
  await found.tap();
}

async function openInfo(phone: Phone, section: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').tap();
  await expect(text(phone, 'Roles').first()).toBeVisible();
  await tap(phone, section);
}

async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}

async function showChannels(phone: Phone) {
  await phone.screen.keyboard.hide();
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await expect(text(phone, 'announcements').first()).toBeVisible();
}

const top = async (phone: Phone, name: string) => (await text(phone, name).first().boundingBox())!.y;

test.beforeAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
  }
});

test('channels can be sorted and put under a category', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await showChannels(bob);
  const before = await top(bob, 'announcements') < await top(bob, 'general');
  await openInfo(alice, 'Order and categories');
  await alice.screen.getByLabel(before ? 'Move #announcements down' : 'Move #announcements up').tap();
  await tap(alice, 'Save order');
  await expect(text(alice, 'Order saved.')).toBeVisible();
  await expect.poll(async () => await top(bob, 'announcements') < await top(bob, 'general'), { timeout: 40_000 }).toBe(!before);

  await tap(alice, '#general');
  await fill(alice.screen.getByLabel('Category'), `Evenings ${tag}`);
  await alice.screen.keyboard.hide();
  await tap(alice, 'Use this category');
  await tap(alice, 'Save order');
  await expect(text(bob, `Evenings ${tag}`)).toBeVisible({ timeout: 40_000 });
  // Bob can still read and write there.
  await openChannel(bob, 'general');
  await closeSheet(alice);
});

test('a Space can get another name and an icon', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openInfo(bob, 'Members');
  await expect(text(bob, 'Name and icon')).not.toBeVisible();
  await closeSheet(bob);

  pushFixture(alice, 'photo.png', '/sdcard/Pictures/haydn-icon.png');
  await openInfo(alice, 'Name and icon');
  await fill(alice.screen.getByLabel('Space name'), `Studio ${tag}`);
  await alice.screen.keyboard.hide();
  await tap(alice, 'Choose an icon');
  await tapNewestPhoto(alice, 'haydn-icon.png');
  await expect(text(alice, 'Change icon')).toBeVisible();
  await tap(alice, 'Save Space');
  await expect(text(alice, 'Space saved.')).toBeVisible();
  await closeSheet(alice);
  await showChannels(bob);
  await expect(text(bob, `Studio ${tag}`).first()).toBeVisible({ timeout: 40_000 });
  // Without a connection to look it up again, the icon comes from the phone itself.
  adb(bob, 'shell', 'am', 'force-stop', APP);
  await bob.launchApp(APP);
  await openTab(bob, 'Spaces');
  await showChannels(bob);
  await expect(text(bob, `Studio ${tag}`).first()).toBeVisible();
});
