import { execFileSync, spawnSync } from 'node:child_process';
import { join } from 'node:path';
import { expect, test, type Phone } from './support/phones';
import { createAccount, enterPin, fill, joinSpace, openChannel, openChat, openTab, inviteLink, send, servers, text, tapAdd } from './support/haydn';

// Needs Alice and Bob, with any history. Deletes Bob's account and gives his phone a new one, for the tests after this.
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
// An account that knows this hub too makes Spaces on both. A phone asks about a hub that the link doesn't name.
const BACKUP = process.env.HAYDN_HUB2_URL ?? 'http://10.0.2.2:8789';
const RELAY = (process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787').split(',')[0];
const tag = Date.now().toString(36).slice(-4);
const shared = `Garden ${tag}`;
const his = `Bobs ${tag}`;

const data = (path: string) => join(__dirname, '../.run', path);
const relay = (question: string) =>
  execFileSync('sqlite3', [data('relay-data/haydn_relay_meta.sqlite'), question], { encoding: 'utf8' }).trim();
function onHub(words: string) {
  const { status } = spawnSync('grep', ['-rqa', words, data('space-data')]);
  // Anything else means that it couldn't look everywhere.
  if (status !== 0 && status !== 1) throw new Error(`grep in space-data ended with ${status}`);
  return status === 0;
}

test.describe.configure({ mode: 'serial' });
test.afterAll(() => { for (const name of ['relay', 'space']) servers('resume', name); });

async function tap(phone: Phone, label: string | RegExp, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  for (let i = 0; i < 8 && !(await found.isVisible()); i++) await phone.screen.swipe('up');
  await found.tap();
}

async function invite(phone: Phone) {
  await openTab(phone, 'Chats');
  await phone.screen.getByLabel('New chat').tap();
  await text(phone, 'Create one-time invite').tap();
  await expect(text(phone, 'Copy link')).toBeVisible();
  return inviteLink(phone);
}

async function accept(phone: Phone) {
  await text(phone, /^Requests \(\d+\)/).first().tap({ timeout: 45_000 });
  await text(phone, 'Accept').first().tap();
}

async function createSpace(phone: Phone, name: string) {
  await openTab(phone, 'Spaces');
  // A restored phone asks once about the second server of the Space from 9-two-hubs.test.ts.
  await new Promise((done) => setTimeout(done, 3_000));
  if (await text(phone, 'Use it').isVisible()) await text(phone, 'Use it').tap();
  await tapAdd(phone);
  await text(phone, 'Create Space').first().tap();
  await fill(phone.screen.getByRole('textfield').first(), name);
  await fill(phone.screen.getByRole('textfield').last(), HUB);
  await phone.screen.keyboard.hide();
  await text(phone, 'Create Space').last().tap();
  await text(phone, 'Invite').first().tap();
  const id = await text(phone, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(phone, /^[0-9a-f]{24}$/).getText();
  await phone.screen.getByLabel('Close Invite people').tap();
  // An owner who knows a second hub adds it a moment later. Without it in the link, the other phone asks before using it.
  const both = await expect(text(phone, '2 hubs')).toBeVisible({ timeout: 15_000 }).then(() => true, () => false);
  return `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}${both ? `&hub2=${encodeURIComponent(BACKUP)}` : ''}`;
}

/** Up to the moment when the servers are asked. */
async function deleteAccount(phone: Phone, ownsSpace: boolean, done: () => Promise<boolean>) {
  await openTab(phone, 'You');
  await tap(phone, 'Delete account');
  await expect(text(phone, 'What stays')).toBeVisible();
  if (ownsSpace) await tap(phone, /^Delete (this Space|these \d+ Spaces) too$/);
  await tap(phone, 'Delete my account');
  await expect(text(phone, 'Delete your account?')).toBeVisible();
  await text(phone, 'Delete for good').tap();
  await enterPin(phone, done);
}

let deletedBefore = 0;

test('Bob has a chat, a Space of his own and a post in another one', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(bob, 'Chats');
  await bob.openUrl(await invite(alice));
  await expect(text(bob, /^Send (private )?request$/)).toBeVisible();
  await bob.screen.keyboard.hide();
  await text(bob, /^Send (private )?request$/).tap();
  await accept(alice);
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 45_000 });
  await send(alice, `Hello Bob ${tag}`);
  await openTab(bob, 'Chats');
  await expect(text(bob, new RegExp(`Hello Bob ${tag}`)).first()).toBeVisible({ timeout: 60_000 });

  await joinSpace(alice, his, await createSpace(bob, his));
  // Last, so that it stays the open one on Alice's phone.
  await joinSpace(bob, shared, await createSpace(alice, shared));
  await openChannel(alice, 'general');
  await openChannel(bob, 'general');
  await send(bob, `Tomatoes ${tag}`);
  await expect(text(alice, `Tomatoes ${tag}`)).toBeVisible({ timeout: 30_000 });
  await send(alice, `Carrots ${tag}`);
  expect(onHub(`Tomatoes ${tag}`)).toBe(true);
});

test('a hub that does not answer is named, and trying again finishes it', async ({ phones: { bob } }) => {
  test.setTimeout(300_000);
  deletedBefore = Number(relay('SELECT COUNT(*) FROM deleted_accounts WHERE until_ms IS NULL'));
  servers('pause', 'space');
  const title = text(bob, 'Your account isn’t deleted everywhere yet');
  await deleteAccount(bob, true, () => text(bob, /^Deleting your account$|^Your account isn’t deleted/).first().isVisible());
  await expect(title).toBeVisible({ timeout: 150_000 });
  await expect(text(bob, HUB)).toBeVisible();
  await expect(text(bob, 'Keep my account')).not.toBeVisible();
  expect(Number(relay('SELECT COUNT(*) FROM deleted_accounts WHERE until_ms IS NULL'))).toBe(deletedBefore + 1);

  servers('resume', 'space');
  await text(bob, 'Try again').tap();
  // The start screen of a new phone.
  await expect(text(bob, 'Create account')).toBeVisible({ timeout: 120_000 });
  expect(onHub(`Tomatoes ${tag}`)).toBe(false);
  expect(onHub(his)).toBe(false);
});

test('Alice sees that Bob is gone', async ({ phones: { alice } }) => {
  test.setTimeout(200_000);
  // Bob's own Space went with him.
  const notice = text(alice, `“${his}” was deleted`);
  await expect.poll(async () => {
    // His Spaces from earlier tests come up one after the other.
    if (!(await notice.isVisible()) && await text(alice, /^“.*” was deleted$/).isVisible()) await text(alice, 'OK').tap();
    return notice.isVisible();
  }, { timeout: 60_000 }).toBe(true);
  await text(alice, 'OK').tap();
  for (let i = 0; i < 3 && await text(alice, /^“.*” was deleted$/).isVisible(); i++) await text(alice, 'OK').tap();
  await openTab(alice, 'Spaces');
  await openChannel(alice, 'general');
  // Every Space has a channel with this name. Hers is only in the right one, once it has loaded.
  await expect(text(alice, `Carrots ${tag}`)).toBeVisible({ timeout: 30_000 });
  await expect(text(alice, `Tomatoes ${tag}`)).not.toBeVisible({ timeout: 30_000 });

  await openTab(alice, 'Chats');
  await text(alice, 'Bob').first().tap();
  await expect(text(alice, 'This person deleted their account.').first()).toBeVisible({ timeout: 90_000 });
  await expect(text(alice, `Hello Bob ${tag}`)).toBeVisible();
  await expect(alice.screen.getByLabel('Attach photo or file')).not.toBeVisible();
});

test('a new account starts empty, and is kept when no server answers', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await bob.openUrl(await invite(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'A new start' }, RELAY);
  await accept(alice);
  await openChat(bob, 'Alice');
  await expect(text(bob, `Hello Bob ${tag}`)).not.toBeVisible();

  servers('pause', 'relay');
  await deleteAccount(bob, false, () => text(bob, /^Deleting your account$|^Your account wasn’t deleted$/).first().isVisible());
  await expect(text(bob, 'Your account wasn’t deleted')).toBeVisible({ timeout: 150_000 });
  await expect(text(bob, RELAY)).toBeVisible();
  await text(bob, 'Erase this phone anyway').tap();
  await expect(text(bob, 'Erase Haydn on this phone?')).toBeVisible();
  await text(bob, 'Cancel').tap();
  servers('resume', 'relay');
  await text(bob, 'Keep my account').tap();
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await send(bob, `Still here ${tag}`);
  await openTab(alice, 'Chats');
  await expect(text(alice, new RegExp(`Still here ${tag}`)).first()).toBeVisible({ timeout: 60_000 });
});
