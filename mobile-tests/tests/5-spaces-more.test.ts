import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, joinSpace, openChannel, openChat, openTab, send, servers, text } from './support/haydn';

// Needs Alice and Bob from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts. Makes a Space of its own.
const FIRST = 'http://10.0.2.2:8788';
const SECOND = 'http://10.0.2.2:8789';
const tag = Date.now().toString(36).slice(-4);
const name = `More ${tag}`;
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
let id = '';
let code = '';

test.describe.configure({ mode: 'serial' });
test.skip(!!process.env.HAYDN_HUB_URL, 'Only the local servers can be paused.');
test.afterAll(() => { for (const server of ['relay', 'space', 'space2']) servers('resume', server); });

async function tap(phone: Phone, label: string, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  for (let i = 0; i < 8 && !(await found.isVisible()); i++) await phone.screen.swipe('up');
  await found.tap();
}

test('a vault goes on when Haydn is closed while it is being made', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(alice, 'Spaces');
  await text(alice, 'Add').first().tap();
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), name);
  await fill(alice.screen.getByRole('textfield').last(), FIRST);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await alice.screen.getByLabel('Close sheet').first().tap();
  await joinSpace(bob, name, `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(FIRST)}`);

  await openChannel(alice, 'core-vault');
  await text(alice, 'Activate encrypted vault').first().tap();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Activate encrypted vault').last().tap();
  adb(alice, 'shell', 'am', 'force-stop', APP);
  await wait(2);
  await alice.launchApp(APP);
  await openTab(alice, 'Spaces');
  await expect(text(alice, name).first()).toBeVisible();
  await openChannel(alice, 'core-vault');
  await wait(10);
  // It was made in time, or the owner is asked again. Either way one group must come out of it.
  const encrypted = text(alice, 'Private vault · Encrypted');
  if (!(await encrypted.isVisible())) {
    await text(alice, 'Activate encrypted vault').first().tap();
    if (await text(alice, 'Bob').last().isVisible()) await text(alice, 'Bob').last().tap();
    await text(alice, 'Activate encrypted vault').last().tap();
  }
  await expect(encrypted).toBeVisible({ timeout: 60_000 });
  await openChannel(bob, 'core-vault');
  await text(bob, 'Use this group').first().tap({ timeout: 60_000 });
  await expect(text(bob, 'Private vault · Encrypted')).toBeVisible();
  await send(alice, `Vault A ${tag}`);
  await expect(text(bob, `Vault A ${tag}`)).toBeVisible();
  await send(bob, `Vault B ${tag}`);
  await expect(text(alice, `Vault B ${tag}`)).toBeVisible();
  // A second group for the same channel would show up here.
  await openTab(bob, 'Chats');
  await expect(text(bob, new RegExp(`core-vault.*${name}|${name}.*core-vault`))).not.toHaveCount(2);
});

test('a link still works when its first server is down', async ({ phones: { alice, bob } }) => {
  test.setTimeout(420_000);
  await openTab(alice, 'Spaces');
  await alice.screen.getByLabel('Space info and members').first().tap();
  await tap(alice, 'Hub settings');
  const button = text(alice, 'Add backup hub');
  for (let i = 0; i < 8 && !(await button.isVisible()); i++) await alice.screen.swipe('up');
  const fields = alice.screen.getByRole('textfield');
  await fill(fields.nth((await fields.count()) - 2), SECOND);
  await alice.screen.keyboard.hide();
  await button.tap();
  await expect(text(alice, 'Hub added.')).toBeVisible({ timeout: 30_000 });
  await alice.screen.keyboard.hide();
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
  await wait(60);

  // Haydn asks as soon as he looks at the Space, unless another Space of his is on that server already.
  await openTab(bob, 'Spaces');
  await text(bob, 'Use it').tap({ timeout: 40_000 }).catch(() => {});
  await expect(text(bob, '2 hubs')).toBeVisible();
  // Bob leaves, so that he has to join through the link again.
  await bob.screen.getByLabel('Space info and members').first().tap();
  await tap(bob, 'Leave Space');
  await expect(text(bob, 'Leave Space?')).toBeVisible();
  await text(bob, 'Leave Space').last().tap();
  await expect(text(bob, name)).not.toBeVisible();
  // The second hub hears of it from Alice's phone.
  await wait(60);
  servers('pause', 'space');
  try {
    await bob.openUrl(`haydn://space/${id}?code=${code}&hub=${encodeURIComponent(FIRST)}&hub2=${encodeURIComponent(SECOND)}`);
    await text(bob, 'Join Space').last().tap();
    await expect(text(bob, name).first()).toBeVisible({ timeout: 60_000 });
    await openChannel(bob, 'general');
    await send(bob, `Through the second ${tag}`);
    // Without the owner's phone, only Bob's can bring this to the first server.
    adb(alice, 'shell', 'am', 'force-stop', APP);
  } finally {
    servers('resume', 'space');
  }
  await wait(60);
  servers('pause', 'space2');
  try {
    await alice.launchApp(APP);
    await openTab(alice, 'Spaces');
    await openChannel(alice, 'general');
    await expect(text(alice, `Through the second ${tag}`)).toHaveCount(1, { timeout: 60_000 });
  } finally {
    servers('resume', 'space2');
  }
});

test('a message goes out at once while Haydn waits for a silent Space server', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  for (const [phone, other] of [[alice, 'Bob'], [bob, 'Alice']] as const) { await openTab(phone, 'Chats'); await openChat(phone, other); }
  for (const hub of ['space', 'space2']) servers('pause', hub);
  try {
    // A start asks every server for news.
    adb(bob, 'shell', 'am', 'force-stop', APP);
    await bob.launchApp(APP);
    await openChat(bob, 'Alice');
    await send(bob, `Not waiting ${tag}`);
    await expect(text(alice, `Not waiting ${tag}`)).toBeVisible({ timeout: 8_000 });
  } finally {
    for (const hub of ['space', 'space2']) servers('resume', hub);
  }
});
