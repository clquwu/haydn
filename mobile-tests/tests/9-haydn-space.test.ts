import { APP, expect, test, type Phone } from './support/phones';
import { adb, createAccount, field, fill, openTab, RELAY, servers, setupStep, skipLockStep, startOver, tapAdd, text, useServers } from './support/haydn';
import { emptyPhone } from './support/restore';

test.describe.configure({ mode: 'serial' });
test.skip(!!process.env.HAYDN_HUB_URL && !process.env.HAYDN_LOCAL_HTTPS, 'Needs local servers.');

// New accounts join Haydn's own Space, unless they turn that off. Here it is one that Alice makes. Empties both phones.
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const tag = Date.now().toString(36).slice(-4);
const space = `Haydn ${tag}`;
let link = '';

/** Bob sets up a new account up to the last step. */
async function setUp(bob: Phone, name: string, soon = true) {
  emptyPhone(bob, soon);
  adb(bob, 'shell', `run-as ${APP} sh -c 'mkdir -p files; echo "${link}" > files/haydn-space'`);
  await bob.launchApp(APP);
  await useServers(bob, RELAY);
  await setupStep(bob, 'Create account', 'What’s your name?');
  await fill(field(bob, 0), name);
  await setupStep(bob, 'Continue', 'Choose a username');
  await setupStep(bob, 'Skip', 'Got an invite?');
  await expect(text(bob, 'Join the Haydn Space')).toBeVisible();
}

async function finish(bob: Phone) {
  await text(bob, 'Finish').tap();
  await skipLockStep(bob);
  await openTab(bob, 'Spaces');
}

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.afterAll(() => servers('servers'));

test('a new account is in the Haydn Space', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await createAccount(alice, 'Alice');
  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), space);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  const id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await alice.screen.getByLabel('Close Invite people').tap();
  link = `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`;

  await setUp(bob, 'Bob');
  await finish(bob);
  await expect(text(bob, space).first()).toBeVisible({ timeout: 30_000 });
  await expect(text(bob, '2 members')).toBeVisible();
});

test('it joins hours after the setup, or when asked to', async ({ phones: { bob } }) => {
  test.setTimeout(240_000);
  await setUp(bob, 'Later', false);
  await finish(bob);
  const later = text(bob, 'You’ll join the Haydn Space within a few hours.');
  await expect(later).toBeVisible({ timeout: 30_000 });
  adb(bob, 'shell', `am force-stop ${APP}`);
  await bob.launchApp(APP);
  await openTab(bob, 'Spaces');
  await expect(later).toBeVisible({ timeout: 30_000 });
  await expect(text(bob, space)).not.toBeVisible();
  await text(bob, 'Join now').tap();
  await expect(text(bob, space).first()).toBeVisible({ timeout: 60_000 });
  await expect(later).not.toBeVisible();
});

test('nobody has to', async ({ phones: { bob } }) => {
  test.setTimeout(180_000);
  await setUp(bob, 'Ben');
  await text(bob, 'Join the Haydn Space').tap();
  await finish(bob);
  await new Promise((done) => setTimeout(done, 20_000));
  await expect(text(bob, space)).not.toBeVisible();
});

test('the account is there at once while the server of the Space is down, and joins later', async ({ phones: { bob } }) => {
  test.setTimeout(300_000);
  await setUp(bob, 'Billy');
  servers('stop', 'space');
  await finish(bob);
  await new Promise((done) => setTimeout(done, 10_000));
  await expect(text(bob, space)).not.toBeVisible();
  servers('servers');
  // It asks again after a minute, then after two.
  await expect(text(bob, space).first()).toBeVisible({ timeout: 200_000 });
});
