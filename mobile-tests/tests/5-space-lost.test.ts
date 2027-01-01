import { appendFileSync, existsSync, mkdirSync, readFileSync, renameSync } from 'node:fs';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, addBackupHub, fill, joinSpace, openChannel, openTab, RELAY, send, servers, tapAdd, tapInSheet, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';

/*
 * One server of a Space can lose it, or say that it was deleted although it wasn't. Its word alone ends nothing while another one
 * has the Space. Needs Alice and Bob from 1-chat.test.ts. Makes Spaces of its own on two servers. The restore empties Bob's phone.
 */
const FIRST = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const SECOND = process.env.HAYDN_HUB2_URL ?? 'http://10.0.2.2:8789';
const tag = Date.now().toString(36).slice(-4);
const run = join(__dirname, '../.run');
type Hub = 'space' | 'space2';
const folder = (hub: Hub, id: string) => join(run, `${hub}-data/spaces`, id);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

/** Until Alice's phone has copied his membership, the second server says that he isn't in the Space, and that counts. */
const bobIsOnSecond = (id: string) =>
  expect.poll(() => /"member_count": *2/.test(readFileSync(join(folder('space2', id), 'meta.json'), 'utf8')), { timeout: 200_000, intervals: [3_000] }).toBe(true);

test.describe.configure({ mode: 'serial' });
test.skip(!!process.env.HAYDN_HUB_URL && !process.env.HAYDN_LOCAL_HTTPS, 'Needs both local servers.');
test.afterAll(() => servers('servers'));

/** As after a deletion that nobody here asked for. */
function saysDeleted(hub: Hub, id: string) {
  servers('stop', hub);
  appendFileSync(join(run, `${hub}-data/deleted.log`), `space ${id}\n`);
}
/** Set aside, so that it can come back. */
const aside = (hub: Hub, id: string) => join(run, 'lost-spaces', `${hub}-${id}`);
function loses(hub: Hub, id: string) {
  servers('stop', hub);
  mkdirSync(join(run, 'lost-spaces'), { recursive: true });
  renameSync(folder(hub, id), aside(hub, id));
}

const tap = (phone: Phone, label: string | RegExp, last = false) => tapInSheet(phone, last ? text(phone, label).last() : text(phone, label).first());
async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}
async function openAgain(phone: Phone, name: string) {
  await phone.terminateApp(APP);
  await phone.launchApp(APP);
  await openTab(phone, 'Spaces');
  await text(phone, name).first().tap();
  await openChannel(phone, 'general');
}

/** A Space of Alice's on both servers. */
async function makeSpace(alice: Phone, name: string) {
  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), name);
  await fill(alice.screen.getByRole('textfield').last(), FIRST);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  const id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await alice.screen.getByLabel('Close Invite people').tap();
  await openChannel(alice, 'general');
  if (!(await text(alice, '2 hubs').isVisible())) {
    await alice.screen.getByLabel('Space info and members').first().tap();
    await tap(alice, 'Hub settings');
    await addBackupHub(alice, SECOND);
    await text(alice, /^Whoever runs this server can read the Space, except private vaults, and change it\./).scrollIntoViewIfNeeded();
    await closeSheet(alice);
  }
  await openChannel(alice, 'general');
  await send(alice, `First post ${tag}`);
  await expect.poll(() => existsSync(folder('space2', id)), { timeout: 100_000 }).toBe(true);
  // The posts are copied a minute after the last copy.
  await wait(75);
  return { id, link: `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(FIRST)}&hub2=${encodeURIComponent(SECOND)}` };
}

test('a Space goes only when both of its servers say that it was deleted', async ({ phones: { alice, bob } }) => {
  test.setTimeout(1_200_000);
  const name = `Alone ${tag}`;
  const { id, link } = await makeSpace(alice, name);
  await openTab(bob, 'Spaces');
  await joinSpace(bob, name, link);
  await openChannel(bob, 'general');
  await expect(text(bob, `First post ${tag}`)).toBeVisible({ timeout: 30_000 });
  await bobIsOnSecond(id);

  saysDeleted('space', id);
  servers('servers');
  await expect.poll(async () => {
    await bob.screen.getByLabel('Space info and members').first().tap();
    const said = await expect(text(bob, /^The first server of this Space says that it was deleted/)).toBeVisible({ timeout: 5_000 }).then(() => true, () => false);
    await closeSheet(bob);
    return said;
  }, { timeout: 150_000, intervals: [10_000] }).toBe(true);
  await expect(text(bob, `First post ${tag}`)).toBeVisible();
  await expect(text(bob, `“${name}” was deleted`)).not.toBeVisible();

  // One that doesn't answer hasn't confirmed it either.
  servers('stop', 'space2');
  await openAgain(bob, name);
  await wait(60);
  await expect(text(bob, `First post ${tag}`)).toBeVisible();
  await expect(text(bob, `“${name}” was deleted`)).not.toBeVisible();

  saysDeleted('space2', id);
  servers('servers');
  // It asks the others again after a minute, then after twice as long each time.
  await expect(text(bob, `“${name}” was deleted`)).toBeVisible({ timeout: 600_000 });
  await text(bob, 'OK').tap();
  await expect(text(bob, name)).not.toBeVisible();
});

test('an invite works although its first server lost the Space', async ({ phones: { alice, bob } }) => {
  test.setTimeout(600_000);
  const name = `Invited ${tag}`;
  const { id, link } = await makeSpace(alice, name);
  // Her phone would bring it back to the first server.
  await alice.terminateApp(APP);
  loses('space', id);
  servers('servers');
  await openTab(bob, 'Spaces');
  await joinSpace(bob, name, link);
  await openChannel(bob, 'general');
  await expect(text(bob, `First post ${tag}`)).toBeVisible({ timeout: 45_000 });
  await send(bob, `Joined over the second ${tag}`);
  await alice.launchApp(APP);
  await openAgain(alice, name);
  await expect(text(alice, `Joined over the second ${tag}`)).toBeVisible({ timeout: 90_000 });
});

test('a restore says when nobody knows the Space, and opens it on the second server once that has it again', async ({ phones: { alice, bob } }) => {
  test.setTimeout(1_200_000);
  const name = `Restored ${tag}`;
  const { id, link } = await makeSpace(alice, name);
  await openTab(bob, 'Spaces');
  await joinSpace(bob, name, link);
  await openChannel(bob, 'general');
  await expect(text(bob, `First post ${tag}`)).toBeVisible({ timeout: 30_000 });
  // The list of Spaces is saved up to 50 s after a change.
  await wait(75);
  await bobIsOnSecond(id);
  const words = await readWords(bob);
  await alice.terminateApp(APP);
  for (const hub of ['space', 'space2'] as const) loses(hub, id);
  servers('servers');
  emptyPhone(bob);
  await restoreFrom(bob, 'Bob', words, RELAY);
  await openTab(bob, 'Spaces');
  // A Space from the previous test can ask whether to also use the second server.
  const prompt = text(bob, 'Use another server?');
  const entry = text(bob, 'Add').or(text(bob, /^Spaces from your backup/)).first();
  await expect.poll(async () => {
    if (await prompt.isVisible()) await text(bob, 'Use it').tap();
    return entry.isVisible();
  }, { timeout: 60_000, intervals: [1_000] }).toBe(true);
  await entry.tap();
  const nowhere = text(bob, 'From your backup. It can’t be found right now.');
  await expect.poll(async () => {
    if (await prompt.isVisible()) await text(bob, 'Use it').tap();
    return nowhere.first().isVisible();
  }, { timeout: 180_000, intervals: [2_000] }).toBe(true);

  servers('stop', 'space2');
  renameSync(aside('space2', id), folder('space2', id));
  servers('servers');
  await expect.poll(async () => {
    if (await prompt.isVisible()) await text(bob, 'Use it').tap();
    return nowhere.first().isVisible();
  }, { timeout: 60_000, intervals: [1_000] }).toBe(true);
  await nowhere.first().tap();
  await tap(bob, 'Try again');
  await expect(text(bob, name).first()).toBeVisible({ timeout: 90_000 });
  await openChannel(bob, 'general');
  await expect(text(bob, `First post ${tag}`)).toBeVisible({ timeout: 45_000 });
});
