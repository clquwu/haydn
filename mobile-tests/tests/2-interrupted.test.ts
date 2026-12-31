import { talks } from './support/calls';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, arrivesBelow, lock, lockedCallButton, notifications, openActions, openChat, openFiles, openTab, pushFixture, send, servers,
  setOffline, text, unlock } from './support/haydn';

// Needs the chat from 1-chat.test.ts, and `turnserver` (brew install coturn).
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

test.beforeEach(async ({ phones: { alice, bob } }) => {
  for (const [phone, other] of [[alice, 'Bob'], [bob, 'Alice']] as const) { await openTab(phone, 'Chats'); await openChat(phone, other); await phone.screen.keyboard.hide(); }
});
test.afterAll(({ phones: { alice, bob } }) => { for (const phone of [alice, bob]) setOffline(phone, false); servers('resume', 'relay'); servers('resume', 'relay2'); });

test('a voice note that could not be sent is still there to try again', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await send(alice, `Before the note ${tag}`);
  await expect(text(bob, `Before the note ${tag}`)).toBeVisible();
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Record a voice note').tap();
  await expect(text(alice, /^Recording · ([3-9]|\d\d)s/)).toBeVisible();
  await alice.screen.getByLabel('Review recording').tap();
  await expect(text(alice, /^Review voice note · /)).toBeVisible();
  // Android can only record into a file. It is gone again once the recording stops.
  expect(adb(alice, 'shell', `run-as ${APP} sh -c 'ls no_backup/haydn-voice-drafts 2>/dev/null || true'`).trim()).toBe('');
  setOffline(alice, true);
  try {
    await alice.screen.getByLabel('Send voice note').tap();
    // The chat is closed while Haydn still tries.
    await openTab(alice, 'Chats');
    await wait(30);
  } finally {
    setOffline(alice, false);
  }
  await openChat(alice, 'Bob');
  // Either it waits for another try, or it went out by itself once the network was back. Never both, and never neither.
  const waits = text(alice, /^Review voice note · /);
  await wait(10);
  if (await waits.isVisible()) await alice.screen.getByLabel('Send voice note').tap();
  await arrivesBelow(bob, bob.screen.getByLabel('Play voice note'), `Before the note ${tag}`, 60_000);
  await expect(waits).not.toBeVisible();
});

test('answering from the lock screen keeps a recording for later', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await send(bob, `Before the locked call ${tag}`);
  await expect(text(alice, `Before the locked call ${tag}`)).toBeVisible();
  await bob.screen.keyboard.hide();
  await alice.screen.getByLabel('Record a voice note').tap();
  await expect(text(alice, /^Recording · ([3-9]|\d\d)s/)).toBeVisible();
  lock(alice);
  try {
    await wait(3);
    await bob.screen.getByLabel('Audio call').tap();
    await expect.poll(() => notifications(alice), { timeout: 25_000 }).toContain('Incoming call');
    await lockedCallButton(alice, /answer/i);
    adb(alice, 'shell', 'sleep 2; input text 1234; sleep 1; input keyevent KEYCODE_ENTER');
    for (const phone of [alice, bob]) await talks(phone);
    await wait(3);
    await bob.screen.getByLabel('End call').tap();
  } finally {
    await unlock(alice);
  }
  adb(alice, 'shell', `am start -n ${APP}/.MainActivity`);
  await openChat(alice, 'Bob');
  await expect(text(alice, /^Review voice note · /)).toBeVisible();
  await alice.screen.getByLabel('Send voice note').tap();
  await arrivesBelow(bob, bob.screen.getByLabel('Play voice note'), `Before the locked call ${tag}`);
});

test('a download that fails leaves the file that was there', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  const name = `kept-${tag}.txt`;
  pushFixture(alice, 'notes.txt', `/sdcard/Download/${name}`);
  await alice.screen.getByLabel('Attach photo or file').tap();
  await openFiles(alice);
  await text(alice, name).first().tap();
  await text(alice, 'Send').last().tap();
  await expect(text(bob, name).last()).toBeVisible();
  adb(bob, 'shell', `echo 'My own file' > /sdcard/Download/${name}`);
  adb(bob, 'shell', 'content call --uri content://media --method scan_volume --arg external_primary');
  const save = async () => {
    await openActions(bob, name);
    await bob.screen.getByLabel('Save file').tap();
    // Tapping the file that is there and then Save asks whether to replace it.
    await expect(text(bob, /^save$/i)).toBeVisible();
    if (await text(bob, name).count()) await text(bob, name).first().tap();
    if (await text(bob, /^save$/i).isVisible()) await text(bob, /^save$/i).tap();
    await wait(1);
    if (await text(bob, /^(ok|replace|overwrite)$/i).isVisible()) await text(bob, /^(ok|replace|overwrite)$/i).tap();
    await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
  };
  servers('pause', 'relay');
  try {
    await save();
    await wait(35);
    expect(adb(bob, 'shell', `cat /sdcard/Download/${name}`)).toContain('My own file');
  } finally {
    servers('resume', 'relay');
  }
  await save();
  await expect.poll(() => adb(bob, 'shell', `cat /sdcard/Download/${name.replace('.txt', '')}*`), { timeout: 40_000 }).toContain('Haydn two-phone test file');
  for (const phone of [alice, bob]) adb(phone, 'shell', `rm /sdcard/Download/${name.replace('.txt', '')}*`);
});

test('silent servers don’t get in the way of opening the app', async ({ phones: { alice } }) => {
  test.setTimeout(180_000);
  // They take connections and never answer, like a very slow network.
  servers('pause', 'relay');
  servers('pause', 'relay2');
  try {
    for (const time of [1, 2, 3]) {
      adb(alice, 'shell', 'am', 'force-stop', APP);
      await alice.launchApp(APP);
      await openChat(alice, 'Bob');
      await send(alice, `Opened ${time} ${tag}`);
      // The screen and the service both open the account. The second one must not end what the first one opened.
      for (let i = 0; i < 8; i++) {
        await wait(2);
        await expect(text(alice, `Opened ${time} ${tag}`)).toBeVisible({ timeout: 1_000 });
      }
    }
  } finally {
    servers('resume', 'relay');
    servers('resume', 'relay2');
  }
});
