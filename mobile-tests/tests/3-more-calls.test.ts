import { expect, test, type Phone } from './support/phones';
import { adb, arrivesBelow, openChat, send, servers, setOffline, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts, and `turnserver` (brew install coturn).
const timer = /^\d\d:\d\d$/;
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const composer = (phone: Phone) => phone.screen.getByLabel('Attach photo or file');

async function connect(from: Phone, to: Phone, kind: 'Audio' | 'Video') {
  await from.screen.getByLabel(`${kind} call`).tap();
  await to.screen.getByLabel(`Answer with ${kind.toLowerCase()}`).tap();
  for (const phone of [from, to]) await expect(text(phone, timer)).toBeVisible();
}

test.beforeEach(async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  for (const phone of [alice, bob]) await phone.screen.keyboard.hide();
});

test('cameras can be turned off, on and around during a video call', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await connect(alice, bob, 'Video');
  await alice.screen.getByLabel('Switch camera').tap();
  // One side after the other, and then nobody shows anything.
  for (const phone of [alice, bob]) {
    await phone.screen.getByLabel('Turn video off').tap();
    await expect(phone.screen.getByLabel('Turn video on')).toBeVisible();
    await expect(phone.screen.getByLabel('Switch camera')).not.toBeVisible();
  }
  // The phones don't tell each other about cameras, so it stays a video call.
  await expect(text(alice, /video call/i).first()).toBeVisible();
  for (const phone of [bob, alice]) {
    await phone.screen.getByLabel('Turn video on').tap();
    await expect(phone.screen.getByLabel('Turn video off')).toBeVisible();
  }
  await expect(text(bob, /video call/i).first()).toBeVisible();
  await wait(3);
  for (const phone of [alice, bob]) await expect(text(phone, timer)).toBeVisible();
  await bob.screen.getByLabel('End call').tap();
  for (const phone of [alice, bob]) await expect(composer(phone)).toBeVisible();
});

test('turning the phone during a video call changes nothing else', async ({ phones: { alice, bob } }) => {
  await connect(alice, bob, 'Video');
  adb(alice, 'shell', 'settings put system accelerometer_rotation 0');
  try {
    for (const turned of ['1', '0']) {
      adb(alice, 'shell', `settings put system user_rotation ${turned}`);
      await wait(2);
      await expect(alice.screen.getByLabel('End call')).toBeVisible();
      await expect(alice.screen.getByLabel('Turn video off')).toBeVisible();
      for (const phone of [alice, bob]) await expect(text(phone, timer)).toBeVisible();
    }
  } finally {
    adb(alice, 'shell', 'settings put system user_rotation 0');
  }
  await alice.screen.getByLabel('End call').tap();
  await expect(composer(bob)).toBeVisible();
});

test('hanging up works while the server does not answer, and the next call connects', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await connect(alice, bob, 'Audio');
  servers('pause', 'relay');
  try {
    await alice.screen.getByLabel('End call').tap();
    await expect(composer(alice)).toBeVisible({ timeout: 5_000 });
    await wait(2);
  } finally {
    servers('resume', 'relay');
  }
  await expect(composer(bob)).toBeVisible({ timeout: 60_000 });
  await connect(alice, bob, 'Audio');
  await bob.screen.getByLabel('End call').tap();
  await expect(composer(alice)).toBeVisible();
});

test('a call ends on both phones when one of them loses the network for good', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await connect(alice, bob, 'Audio');
  setOffline(alice, true);
  try {
    for (const phone of [alice, bob]) await expect(composer(phone)).toBeVisible({ timeout: 90_000 });
  } finally {
    setOffline(alice, false);
  }
  await send(alice, `Online again ${tag}`);
  await expect(text(bob, `Online again ${tag}`)).toBeVisible({ timeout: 45_000 });
});

test('a call stops a recording, which waits to be sent', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await send(alice, `Before a call ${tag}`);
  await expect(text(bob, `Before a call ${tag}`)).toBeVisible();
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Record a voice note').tap();
  await expect(text(alice, /^Recording · ([3-9]|\d\d)s/)).toBeVisible();
  await bob.screen.getByLabel('Audio call').tap();
  await alice.screen.getByLabel('Answer with audio').tap();
  for (const phone of [alice, bob]) await expect(text(phone, timer)).toBeVisible();
  await bob.screen.getByLabel('End call').tap();
  await expect(text(alice, /^Review voice note · /)).toBeVisible();

  // Listening stops when the app goes to the background, and the recording is still there.
  await alice.screen.getByLabel('Play preview').tap();
  adb(alice, 'shell', 'input keyevent KEYCODE_HOME');
  await wait(1);
  adb(alice, 'shell', 'am start -n chat.haydn.app/.MainActivity');
  await expect(alice.screen.getByLabel('Play preview')).toBeVisible();
  await alice.screen.getByLabel('Send voice note').tap();
  await arrivesBelow(bob, bob.screen.getByLabel('Play voice note'), `Before a call ${tag}`);
});

test('a recording goes on while the phone is turned', async ({ phones: { alice, bob } }) => {
  await send(alice, `Before turning ${tag}`);
  await expect(text(bob, `Before turning ${tag}`)).toBeVisible();
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Record a voice note').tap();
  adb(alice, 'shell', 'settings put system accelerometer_rotation 0; settings put system user_rotation 1');
  try {
    await expect(text(alice, /^Recording · ([4-9]|\d\d)s/)).toBeVisible();
  } finally {
    adb(alice, 'shell', 'settings put system user_rotation 0');
  }
  await alice.screen.getByLabel('Send voice note').tap();
  await arrivesBelow(bob, bob.screen.getByLabel('Play voice note'), `Before turning ${tag}`);
});
