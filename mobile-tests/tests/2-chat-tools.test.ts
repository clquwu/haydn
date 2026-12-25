import { randomBytes } from 'node:crypto';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, openActions, openChat, openFiles, openTab, pushFile, pushFixture, send, setOffline, tapNewestPhoto,
  text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-4);

/** Slows a phone's network down. `full` and `none` bring back normal speed. */
function setNetwork(phone: Phone, speed: string, delay: string) {
  adb(phone, 'emu', 'network', 'speed', speed);
  adb(phone, 'emu', 'network', 'delay', delay);
}

test.beforeEach(async ({ phones: { alice, bob } }) => {
  for (const [phone, other] of [[alice, 'Bob'], [bob, 'Alice']] as const) {
    if (await phone.screen.getByLabel('Attach photo or file').isVisible()) continue;
    await openTab(phone, 'Chats');
    await openChat(phone, other);
  }
});

test.afterAll(({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) { setOffline(phone, false); setNetwork(phone, 'full', 'none'); }
});

test('a message can be hidden on one phone only', async ({ phones: { alice, bob } }) => {
  await send(alice, `Hide me ${tag}`);
  await openActions(bob, `Hide me ${tag}`);
  await bob.screen.getByLabel('Hide on this phone').tap();
  await expect(text(bob, `Hide me ${tag}`)).not.toBeVisible();
  adb(bob, 'shell', 'am', 'force-stop', APP);
  await bob.launchApp(APP);
  await openChat(bob, 'Alice');
  await send(alice, `Still here ${tag}`);
  await expect(text(bob, `Still here ${tag}`)).toBeVisible();
  await expect(text(bob, `Hide me ${tag}`)).not.toBeVisible();
  await expect(text(alice, `Hide me ${tag}`)).toBeVisible();
});

test('searching opens an old message in a long chat', async ({ phones: { alice, bob } }) => {
  test.setTimeout(process.env.HAYDN_PHONE_A ? 400_000 : 150_000);
  await send(alice, `Needle ${tag}`);
  for (let i = 1; i <= 30; i++) await send(alice, `Line ${i} ${tag}`);
  await expect(text(bob, `Line 30 ${tag}`)).toBeVisible();
  await expect(text(bob, `Needle ${tag}`)).not.toBeVisible();
  await openTab(bob, 'Chats');
  await text(bob, 'Search chats & messages').tap();
  await fill(bob.screen.getByRole('textfield').last(), `Needle ${tag}`);
  // Until the result is there, the only match is the search field.
  await expect.poll(() => text(bob, new RegExp(`Needle ${tag}`)).count()).toBeGreaterThan(1);
  await text(bob, new RegExp(`Needle ${tag}`)).last().tap();
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
  await expect(text(bob, `Needle ${tag}`)).toBeVisible();
  await expect(text(bob, `Line 30 ${tag}`)).not.toBeVisible();
});

test('both phones show the same security code', async ({ phones: { alice, bob } }) => {
  const codes: string[] = [];
  for (const phone of [alice, bob]) {
    await phone.screen.keyboard.hide();
    await phone.screen.getByLabel('Chat info').tap();
    const code = text(phone, /^\d{5}( |\n|\d{5})+$/);
    await code.scrollIntoViewIfNeeded();
    codes.push((await code.getText()).trim());
    // Still marked from an earlier run on the same phones.
    if (await text(phone, 'The codes are the same').isVisible()) await text(phone, 'The codes are the same').tap();
    await expect(text(phone, /^You checked this code/)).toBeVisible();
    await phone.screen.getByLabel('Close chat info').tap();
  }
  expect(codes[0].match(/\d{5}/g)).toHaveLength(12);
  expect(codes[1]).toBe(codes[0]);
});

test('messages and a photo get through a very slow network', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  pushFixture(alice, 'photo.png', '/sdcard/Pictures/haydn-slow.png');
  const photos = bob.screen.getByLabel('Photo', { exact: true });
  setNetwork(alice, 'gsm', 'gprs');
  await send(alice, `Slow ${tag}`);
  // The search left Bob far up in the chat.
  await text(bob, 'New messages').tap({ timeout: 60_000 });
  await expect(text(bob, `Slow ${tag}`)).toBeVisible({ timeout: 60_000 });
  await send(bob, `Slow back ${tag}`);
  await expect(text(alice, `Slow back ${tag}`)).toBeVisible({ timeout: 60_000 });
  const before = await photos.count();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await tapNewestPhoto(alice);
  await text(alice, 'Send').tap();
  await expect(photos).toHaveCount(before + 1, { timeout: 120_000 });
  setNetwork(alice, 'full', 'none');
});

test('messages survive the network dropping again and again', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  for (let i = 1; i <= 4; i++) {
    setOffline(alice, i % 2 === 1);
    await send(alice, `Hop ${i} ${tag}`);
  }
  setOffline(alice, false);
  for (let i = 1; i <= 4; i++) {
    await expect(text(bob, `Hop ${i} ${tag}`)).toBeVisible({ timeout: 45_000 });
    await expect(text(bob, `Hop ${i} ${tag}`)).toHaveCount(1);
  }
});

test('a file just under the 7 MB limit arrives, and a larger one is refused', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  const folder = mkdtempSync(join(tmpdir(), 'haydn-'));
  const names = [`big-${tag}.bin`, `toobig-${tag}.bin`];
  try {
    for (const [name, bytes] of [[names[0], 6_900_000], [names[1], 7_600_000]] as const) {
      writeFileSync(join(folder, name), randomBytes(bytes));
      pushFile(alice, join(folder, name), `/sdcard/Download/${name}`);
      await alice.screen.keyboard.hide();
      await alice.screen.getByLabel('Attach photo or file').tap();
      await openFiles(alice);
      await text(alice, name).first().tap();
      if (name.startsWith('toobig')) {
        // The reason appears in a short Android message, which the tests can't read.
        await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
        await new Promise((done) => setTimeout(done, 5_000));
        await expect(text(alice, 'Send file?')).not.toBeVisible();
        await expect(text(alice, name)).not.toBeVisible();
      } else {
        await expect(text(alice, 'Send file?')).toBeVisible();
        await text(alice, 'Send').tap();
        await expect(text(bob, name).last()).toBeVisible({ timeout: 90_000 });
      }
    }
  } finally {
    rmSync(folder, { recursive: true });
    adb(alice, 'shell', 'rm', '-f', ...names.map((name) => `/sdcard/Download/${name}`));
  }
});

test('a call can be muted, put on speaker, and survives a short loss of network', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  const timer = /^\d\d:\d\d$/;
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Video call').tap();
  await bob.screen.getByLabel('Answer with video').tap();
  await expect(text(alice, timer)).toBeVisible();
  for (const [off, on] of [['Mute microphone', 'Unmute microphone'], ['Turn video off', 'Turn video on']]) {
    await alice.screen.getByLabel(off).tap();
    await alice.screen.getByLabel(on).tap();
    await expect(alice.screen.getByLabel(off)).toBeVisible();
  }
  const on = alice.screen.getByLabel('Turn speaker on');
  const [press, then] = (await on.isVisible()) ? ['on', 'off'] : ['off', 'on'];
  await alice.screen.getByLabel(`Turn speaker ${press}`).tap();
  await expect(alice.screen.getByLabel(`Turn speaker ${then}`)).toBeVisible();
  await alice.screen.getByLabel('Switch camera').tap();

  setOffline(bob, true);
  await new Promise((done) => setTimeout(done, 5_000));
  setOffline(bob, false);
  await new Promise((done) => setTimeout(done, 15_000));
  // Either the call is still going on both phones, or it ended on both. One must never be left alone in it.
  const going = () => Promise.all([alice, bob].map((phone) => phone.screen.getByLabel('End call').isVisible()));
  await expect.poll(async () => { const [hers, his] = await going(); return hers === his; }, { timeout: 45_000 }).toBe(true);
  if ((await going())[0]) await alice.screen.getByLabel('End call').tap();
  for (const phone of [alice, bob]) await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 45_000 });
  await send(alice, `After the call ${tag}`);
  await expect(text(bob, `After the call ${tag}`)).toBeVisible();
});

test('a new display name reaches people who already chat with me', async ({ phones: { alice, bob } }) => {
  await openChat(bob, 'Alice');
  await openTab(alice, 'You');
  await text(alice, 'Display name').first().tap();
  await expect(text(alice, /Everybody you chat with gets the new name/)).toBeVisible();
  for (const name of [`Alice ${tag}`, 'Alice']) {
    await fill(alice.screen.getByRole('textfield').first(), name);
    await alice.screen.keyboard.hide();
    await text(alice, 'Save name').tap();
    await expect(text(alice, 'Saved')).toBeVisible();
    await expect(text(alice, name).first()).toBeVisible();
    await expect(text(bob, new RegExp(`is now called ${name}$`)).last()).toBeVisible();
  }
  await openTab(alice, 'Chats');
});
