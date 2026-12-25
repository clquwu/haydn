import { APP, expect, test, type Phone } from './support/phones';
import { adb, enterPin, lock, openChat, openFiles, openTab, pushFixture, send, text, unlock } from './support/haydn';

// Needs the chat from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

async function toggle(phone: Phone, label: string) {
  await openTab(phone, 'You');
  const row = text(phone, label).first();
  for (let i = 0; i < 8 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  await row.scrollIntoViewIfNeeded();
  await row.tap();
  await wait(2);
}

test('a file chosen while Haydn got locked is not sent', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const name = `late-${tag}.txt`;
  pushFixture(alice, 'notes.txt', `/sdcard/Download/${name}`);
  const turnLock = async () => {
    await toggle(alice, 'Screen lock for Haydn');
    await enterPin(alice, () => text(alice, 'Screen lock for Haydn').isVisible());
  };
  await turnLock();
  try {
    await openTab(alice, 'Chats');
    await openChat(alice, 'Bob');
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Attach photo or file').tap();
    await openFiles(alice);
    await expect(text(alice, name).first()).toBeVisible();
    await wait(35);
    await text(alice, name).first().tap();
    await wait(2);
    await expect(text(alice, 'Send file?')).not.toBeVisible();
    await enterPin(alice, async () => await alice.screen.getByLabel('New chat').isVisible() || await alice.screen.getByLabel('Attach photo or file').isVisible());
    await openChat(bob, 'Alice');
    await expect(text(bob, name)).not.toBeVisible();
    await openChat(alice, 'Bob');
    await send(alice, `Unlocked again ${tag}`);
    await expect(text(bob, `Unlocked again ${tag}`)).toBeVisible();
  } finally {
    await turnLock();
    adb(alice, 'shell', `rm /sdcard/Download/${name}`);
  }
});

for (const on of [true, false]) test(`a voice channel goes on with "Stay connected" ${on ? 'on' : 'off'} while the phone is locked`, async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  const spaces = async (phone: Phone) => {
    await openTab(phone, 'Spaces');
    const channels = phone.screen.getByLabel('Show channels or swipe right');
    if (await channels.isVisible()) await channels.tap();
  };
  if (!on) await toggle(bob, 'Stay connected');
  try {
    for (const phone of [alice, bob]) {
      await spaces(phone);
      await text(phone, 'town-hall').first().tap();
      await expect(text(phone, 'Voice connected')).toBeVisible();
    }
    await expect(text(alice, 'Muted')).toHaveCount(2);
    await bob.screen.getByLabel('Unmute').tap();
    await expect(text(alice, 'Muted')).toHaveCount(1);
    adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
    lock(bob);
    await wait(40);
    await expect(text(alice, /1 peer/)).toBeVisible();
    // Still speaking, and Android has not taken the microphone away.
    await expect(text(alice, 'Muted')).toHaveCount(1);
    const about = adb(bob, 'shell', 'dumpsys audio').split('\n').filter((line) => line.includes('pack:chat.haydn.app'));
    const recording = about.pop() ?? '';
    // Android 9 and 10 don't say, and Android 11 says it in the list of what records now.
    const sdk = Number(adb(bob, 'shell', 'getprop ro.build.version.sdk'));
    if (sdk > 30) expect(recording).toContain('not silenced');
    else if (sdk === 30) expect(about.filter((line) => /silenced:/.test(line)).join()).toMatch(/^[^,]*VOICE_COMMUNICATION.*silenced:false/);
    expect(recording).not.toContain('rec stop');
  } finally {
    await unlock(bob);
    adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
    for (const phone of [alice, bob]) if (await phone.screen.getByLabel('Leave voice channel').isVisible()) await phone.screen.getByLabel('Leave voice channel').tap();
    if (!on) await toggle(bob, 'Stay connected');
  }
});
