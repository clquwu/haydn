import { execFileSync } from 'node:child_process';
import { test as base } from '@mobilewright/test';
import { android } from 'mobilewright';
import { APP, expect, textsOn, type Phone } from './support/phones';
import { createAccount, inviteLink, openActions, openChat, openTab, send, text } from './support/haydn';
import { RealPhone } from './support/real';

// By hand, on a phone that has a build with -Phaydn.testCopy=true -Phaydn.shrinkDebug=true. Set HAYDN_REAL_PHONE=<serial>, and
// HAYDN_HOST=127.0.0.1 for the servers, with `adb reverse` on both phones for their ports. Mobilewright starts a helper on every
// phone it sees, so everything but this phone uses another adb server: `adb -P 5038 --one-device none nodaemon server`, and
// ANDROID_ADB_SERVER_PORT=5038.
const serial = process.env.HAYDN_REAL_PHONE;
const RELAYS = 'http://127.0.0.1:8787';
const tag = Date.now().toString(36).slice(-4);
const timer = /^\d\d:\d\d$/;
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

const test = base.extend<{ kept: void }, { phones: { alice: Phone; real: RealPhone } }>({
  phones: [async ({}, use) => {
    const alice = await android.launch({ deviceId: 'haydn_a', bundleId: APP, animations: 'off', actionTimeout: 15_000, expectTimeout: 30_000 });
    try { await use({ alice, real: new RealPhone(serial!) }); } finally { await alice.close(); }
  }, { scope: 'worker', timeout: 120_000 }],
  kept: [async ({ phones }, use, info) => {
    await use();
    if (info.status === info.expectedStatus) return;
    phones.real.keep(info.outputPath('real.txt'));
    execFileSync('sh', ['-c', 'cat > "$0"', info.outputPath('alice.txt')], { input: textsOn(phones.alice) });
    phones.real.stop();
  }, { auto: true }],
});
test.describe.configure({ mode: 'serial' });
test.skip(!serial, 'needs a real phone');

/** The last thing that Android noted about the microphone and the test copy, and nothing about other apps. */
const microphone = (real: RealPhone) => real.shell("dumpsys audio | grep -F 'pack:chat.haydn.app.test' | grep ' rec ' | tail -1").trim();

test('a real phone answers an invite', async ({ phones: { alice, real } }) => {
  test.setTimeout(240_000);
  await createAccount(alice, 'Alice', undefined, RELAYS);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  const link = await inviteLink(alice);
  real.startOver();
  const since = Date.now();
  real.openLink(link);
  await real.see('Continue & send hello', 60);
  console.log(`Real phone: setup shown in ${Math.round((Date.now() - since) / 100) / 10} s`);
  await real.type('Display name', 'Rita');
  await real.hideKeyboard();
  await real.type('Say hello', 'Hello from a real phone');
  await real.hideKeyboard();
  await real.scrollTo('Advanced network settings');
  await real.tap('Advanced network settings');
  await real.scrollTo('Server addresses (comma-separated)');
  // The field may already have the address from the invite.
  if (!real.nodes().some((n) => n.field && n.text.includes(RELAYS))) await real.type('Server addresses (comma-separated)', RELAYS);
  await real.hideKeyboard();
  await real.scrollTo('Continue & send hello');
  const tapped = Date.now();
  await real.tap('Continue & send hello');
  await text(alice, 'Requests (1)').tap({ timeout: 60_000 });
  console.log(`Real phone: account made and request seen in ${Math.round((Date.now() - tapped) / 100) / 10} s`);
  await text(alice, 'Accept').tap();
  await expect(text(alice, /Hello from a real phone/)).toBeVisible();
  await real.see('Alice', 60);
});

test('messages go both ways, and the chat is there after a restart', async ({ phones: { alice, real } }) => {
  test.setTimeout(180_000);
  if (real.find('Attach photo or file').length === 0) await real.tap('Alice');
  await send(alice, `To the real phone ${tag}`);
  await real.see(`To the real phone ${tag}`);
  await real.send(`From the real phone ${tag}`);
  await expect(text(alice, `From the real phone ${tag}`)).toBeVisible();
  await openActions(alice, `From the real phone ${tag}`);
  await text(alice, '👍').tap();
  await real.see(/👍/);
  real.stop();
  await send(alice, `While closed ${tag}`);
  const since = Date.now();
  real.open();
  await real.see('Alice', 60);
  console.log(`Real phone: opened again, chats seen in ${Math.round((Date.now() - since) / 100) / 10} s`);
  if (real.find('Attach photo or file').length === 0) await real.tap('Alice');
  await real.see(`While closed ${tag}`, 60);
  expect(real.find(`To the real phone ${tag}`).length).toBe(1);
});

test('a voice note from the real microphone arrives and plays', async ({ phones: { alice, real } }) => {
  test.setTimeout(120_000);
  await real.hideKeyboard();
  await real.tap(/^Record a voice/);
  await real.see(/^Recording/);
  await wait(5);
  const heard = microphone(real);
  console.log(`Real phone: microphone seen in use: ${heard}`);
  expect(heard).toMatch(/ rec (start|update).* not silenced /);
  await real.tap('Review recording');
  await real.see(/^Review voice note/);
  await real.tap('Send voice note');
  await expect(alice.screen.getByLabel('Play voice note').last()).toBeVisible({ timeout: 60_000 });
  await alice.screen.getByLabel('Play voice note').last().tap();
  await expect(alice.screen.getByLabel('Pause voice note').last()).toBeVisible();
});

for (const [kind, from] of [['Audio', 'alice'], ['Video', 'real']] as const) test(`${kind.toLowerCase()} call with the real phone`, async ({ phones: { alice, real } }) => {
  test.setTimeout(180_000);
  await openTab(alice, 'Chats');
  await openChat(alice, 'Rita');
  await alice.screen.keyboard.hide();
  await real.hideKeyboard();
  if (from === 'alice') {
    await alice.screen.getByLabel(`${kind} call`).tap();
    await real.tap(`Answer with ${kind.toLowerCase()}`, 45);
  } else {
    await real.tap(`${kind} call`);
    await alice.screen.getByLabel(`Answer with ${kind.toLowerCase()}`).tap({ timeout: 45_000 });
  }
  await expect(text(alice, timer)).toBeVisible();
  await real.see(timer, 45);
  await wait(8);
  const heard = microphone(real);
  console.log(`Real phone: in the ${kind} call seen in the list: ${heard}`);
  expect(heard).toMatch(/ rec (start|update).* not silenced /);
  if (kind === 'Video') {
    const cameras = real.shell('dumpsys media.camera | grep -iE "Client Package|Device .* is open|chat.haydn"');
    expect(cameras).toContain('chat.haydn.app.test');
    await real.tap('Switch camera');
    await wait(3);
  }
  await expect(text(alice, timer)).toBeVisible();
  await alice.screen.getByLabel('End call').tap();
  await real.see('Attach photo or file');
});
