import { execFileSync } from 'node:child_process';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, enterPin, fill, openChat, openTab, send, setOffline, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts.
const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
/** How many accounts have a message backup on the local server. */
const backups = () => Number(execFileSync('sqlite3', [
  join(__dirname, '../.run/relay-data/haydn_relay_backups.sqlite'), 'SELECT COUNT(DISTINCT owner_account) FROM backup_chunks',
], { encoding: 'utf8' }));
const open = (phone: Phone) => adb(phone, 'shell', `am start -n ${APP}/.MainActivity`);

async function openSetting(phone: Phone, label: string | RegExp) {
  await openTab(phone, 'You');
  const row = text(phone, label).first();
  for (let i = 0; i < 8 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  await row.scrollIntoViewIfNeeded();
  return row;
}

test('a username can be removed, and nobody finds it afterwards', async ({ phones: { alice } }) => {
  const name = `gone_${tag}`;
  const found = async () => (await fetch(`${RELAY.split(',')[0].replace('10.0.2.2', '127.0.0.1')}/v1/handles/${name}`)).status;
  await (await openSetting(alice, 'Username')).tap();
  await fill(alice.screen.getByRole('textfield').last(), name);
  await alice.screen.keyboard.hide();
  await text(alice, /^(Publish|Update) username$/).last().tap();
  await expect.poll(found, { timeout: 30_000 }).toBe(200);
  await text(alice, 'Remove').last().scrollIntoViewIfNeeded();
  await text(alice, 'Remove').last().tap();
  await expect.poll(found, { timeout: 30_000 }).toBe(404);
  await expect(text(alice, 'Publish username')).toBeVisible();
});

test('Haydn locks after 30 seconds away, and keeps no unsent text', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const locked = () => text(alice, 'Haydn is locked').isVisible();
  const turn = async () => {
    await (await openSetting(alice, 'Screen lock for Haydn')).tap();
    await wait(2);
    await enterPin(alice, () => text(alice, 'Screen lock for Haydn').isVisible());
  };
  const away = async (seconds: number) => {
    adb(alice, 'shell', 'input keyevent KEYCODE_HOME');
    await wait(seconds);
    open(alice);
    await wait(2);
  };
  await turn();
  try {
    await openTab(alice, 'Chats');
    await openChat(alice, 'Bob');
    await fill(alice.screen.getByRole('textfield').last(), `Secret ${tag}`);
    await alice.screen.keyboard.hide();
    await away(5);
    expect(await locked()).toBe(false);
    await expect(text(alice, `Secret ${tag}`)).toBeVisible();

    await away(34);
    // Either Haydn's own lock screen or the phone's question for the PIN in front of it.
    await expect(text(alice, `Secret ${tag}`)).not.toBeVisible();
    await enterPin(alice, async () => await alice.screen.getByLabel('New chat').isVisible() || await alice.screen.getByLabel('Attach photo or file').isVisible());
    await openChat(alice, 'Bob');
    await expect(text(alice, `Secret ${tag}`)).not.toBeVisible();

    // After a restart it asks at once, and a message that came meanwhile is there afterwards.
    adb(alice, 'shell', 'am', 'force-stop', APP);
    await openChat(bob, 'Alice');
    await send(bob, `While locked ${tag}`);
    open(alice);
    await wait(3);
    await expect(text(alice, `While locked ${tag}`)).not.toBeVisible();
    await enterPin(alice, () => alice.screen.getByLabel('New chat').isVisible());
    await openChat(alice, 'Bob');
    await expect(text(alice, `While locked ${tag}`)).toBeVisible();
  } finally {
    await turn();
  }
  await away(34);
  expect(await locked()).toBe(false);
  await expect(text(alice, 'Screen lock for Haydn')).toBeVisible();
});

test('the message backup can be made, turned off and turned on again', async ({ phones: { alice } }) => {
  test.setTimeout(180_000);
  test.skip(!!process.env.HAYDN_RELAY_URL, 'Only the local server can be looked into.');
  await (await openSetting(alice, 'Back up messages now')).tap();
  await enterPin(alice, () => text(alice, /^Backed up \d+ new message|^Message backup is up to date/).isVisible());
  const before = backups();
  expect(before).toBeGreaterThan(0);
  const backup = text(alice, /^(Encrypted message|Message) backup$/).first();
  await backup.scrollIntoViewIfNeeded();
  await backup.tap();
  await expect(text(alice, 'Turn off message backup?')).toBeVisible();
  await text(alice, /^Turn off$/).tap();
  await enterPin(alice, async () => !(await text(alice, 'Back up messages now').isVisible()) && await backup.isVisible());
  await expect.poll(backups, { timeout: 30_000 }).toBe(before - 1);
  await backup.tap();
  await enterPin(alice, () => text(alice, 'Back up messages now').isVisible());
  // Turning it on already sends everything again.
  await expect.poll(backups, { timeout: 30_000 }).toBe(before);
  await text(alice, 'Back up messages now').tap();
  await enterPin(alice, () => text(alice, /^Backed up \d+ new message|^Message backup is up to date/).isVisible());
});

test('a message that ran out of time while its phone was off never shows up', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const autoTime = adb(bob, 'shell', 'settings get global auto_time').trim();
  const setClock = (minutes: number) => {
    const at = Date.now() + minutes * 60_000;
    // The second one is for emulators with an older Android.
    adb(bob, 'shell', `cmd alarm set-time ${at} 2>/dev/null || su 0 env TZ=UTC date @${Math.round(at / 1000)}`);
  };
  const setTimer = async (label: string) => {
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Chat info').tap();
    await text(alice, label).tap();
    await alice.screen.getByLabel('Close chat info').tap();
  };
  for (const [phone, other] of [[alice, 'Bob'], [bob, 'Alice']] as const) { await openTab(phone, 'Chats'); await openChat(phone, other); }
  await setTimer('1 hour');
  await expect(text(bob, 'Alice set new messages to disappear after 1 hour').last()).toBeVisible();
  try {
    // On the screen when the network goes, and still there when its time is up.
    await send(alice, `Seen before ${tag}`);
    await expect(text(bob, `Seen before ${tag}`)).toBeVisible();
    setOffline(bob, true);
    await send(alice, `Never seen ${tag}`);
    adb(bob, 'shell', 'settings put global auto_time 0');
    setClock(62);
    await expect(text(bob, `Seen before ${tag}`)).not.toBeVisible({ timeout: 90_000 });
    setOffline(bob, false);
    await wait(15);
    await expect(text(bob, `Never seen ${tag}`)).not.toBeVisible();
  } finally {
    setOffline(bob, false);
    setClock(0);
    adb(bob, 'shell', `settings put global auto_time ${autoTime}`);
    await setTimer('Off');
  }
  await send(alice, `Still talking ${tag}`);
  await expect(text(bob, `Still talking ${tag}`)).toBeVisible({ timeout: 45_000 });
});
