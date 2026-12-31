import { APP, expect, test, type Phone } from './support/phones';
import { adb, addBackupHub, createAccount, field, fill, openChannel, openTab, send, servers, tapAdd, tapInSheet, text } from './support/haydn';
import { emptyPhone } from './support/restore';

// Needs Alice and Bob from 1-chat.test.ts. In every Space a person has another account, and can have another name.
// The last test empties Bob's phone.
const HUBS = [process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788', process.env.HAYDN_HUB2_URL ?? 'http://10.0.2.2:8789'];
const tag = Date.now().toString(36).slice(-4);
const [first, second] = [`One ${tag}`, `Two ${tag}`];
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const invites: Record<string, { id: string; code: string }> = {};

test.describe.configure({ mode: 'serial' });
test.skip(!!process.env.HAYDN_HUB_URL && !process.env.HAYDN_LOCAL_HTTPS, 'Needs both local servers.');
test.afterAll(() => { for (const hub of ['space', 'space2']) servers('resume', hub); });

const tap = (phone: Phone, label: string, last = false) => tapInSheet(phone, last ? text(phone, label).last() : text(phone, label).first());
async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  for (let i = 0; i < 4 && await phone.screen.getByLabel('Drag handle').isVisible(); i++) {
    adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
    await wait(1);
  }
}
async function showChannels(phone: Phone) {
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
}
async function form(phone: Phone, title: 'Create Space' | 'Join Space') {
  await openTab(phone, 'Spaces');
  await showChannels(phone);
  await tapAdd(phone);
  await text(phone, title).first().tap();
  await expect(text(phone, 'Your name in this Space')).toBeVisible();
}
async function create(alice: Phone, name: string, myName: string) {
  await form(alice, 'Create Space');
  await fill(field(alice, 0), name);
  await fill(field(alice, 2), myName);
  await fill(field(alice, 3), HUBS[0]);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
}
async function readInvite(alice: Phone) {
  await showChannels(alice);
  await text(alice, 'Invite').first().tap();
  const found = { id: await text(alice, /^sp-[0-9a-f]{32}$/).getText(), code: await text(alice, /^[0-9a-f]{24}$/).getText() };
  await closeSheet(alice);
  return found;
}
async function join(bob: Phone, { id, code }: { id: string; code: string }, hubs = HUBS.slice(0, 1), myName?: string) {
  const [hub, hub2] = hubs.map(encodeURIComponent);
  await bob.openUrl(`haydn://space/${id}?code=${code}&hub=${hub}${hub2 ? `&hub2=${hub2}` : ''}`);
  await expect(text(bob, 'Your name in this Space')).toBeVisible();
  if (myName) await fill(field(bob, 2), myName);
  await bob.screen.keyboard.hide();
  await text(bob, 'Join Space').last().tap();
}
const refused = (bob: Phone) => expect(text(bob, 'Check the hub address and Space details.')).toBeVisible({ timeout: 45_000 });

/** Opens the question that names a member's account, as the owner. */
async function askBan(alice: Phone, space: string, member: string) {
  await openTab(alice, 'Spaces');
  await showChannels(alice);
  await text(alice, space).first().tap();
  await openChannel(alice, 'general');
  await alice.screen.getByLabel('Space info and members').first().tap();
  await tap(alice, 'Members');
  await tap(alice, member);
  await tap(alice, 'Ban member');
  return /[0-9a-f]{64}/.exec(await text(alice, /^Block /).getText())![0];
}

test('a Space that was cut off while it was made is there once', async ({ phones: { alice } }) => {
  test.setTimeout(240_000);
  await create(alice, first, 'Alice One');
  await wait(0.4);
  adb(alice, 'shell', `am force-stop ${APP}`);
  await alice.launchApp(APP);
  await openTab(alice, 'Spaces');
  const there = await expect(text(alice, first).first()).toBeVisible({ timeout: 20_000 }).then(() => true, () => false);
  console.log(`SPACE cut off: ${there ? 'made all the same' : 'not made, made again'}`);
  if (!there) await create(alice, first, 'Alice One');
  await expect(text(alice, first).first()).toBeVisible({ timeout: 45_000 });
  await wait(10);
  adb(alice, 'shell', `am force-stop ${APP}`);
  await alice.launchApp(APP);
  await openTab(alice, 'Spaces');
  await expect(text(alice, first).first()).toBeVisible({ timeout: 45_000 });
  // Its name is in the strip at the top and above its channels. A second one would add another.
  expect(await text(alice, first).count()).toBeLessThanOrEqual(2);
  invites[first] = await readInvite(alice);
});

test('two Spaces know a person under two accounts and two names', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await create(alice, second, 'Alice Two');
  await expect(text(alice, second).first()).toBeVisible({ timeout: 45_000 });
  invites[second] = await readInvite(alice);
  await join(bob, invites[first], undefined, 'Bob One');
  await expect(text(bob, '2 members')).toBeVisible({ timeout: 45_000 });
  await openChannel(bob, 'general');
  await send(bob, `In one ${tag}`);
  await join(bob, invites[second], undefined, 'Bob Two');
  await expect(text(bob, 'Your name in this Space')).not.toBeVisible({ timeout: 45_000 });
  const ids: string[] = [];
  for (const [space, name] of [[first, 'Bob One'], [second, 'Bob Two']]) {
    ids.push(await askBan(alice, space, name));
    await text(alice, 'Cancel').tap();
    await closeSheet(alice);
  }
  expect(new Set(ids).size, 'both Spaces know the same account').toBe(2);
  await showChannels(alice);
  await text(alice, first).first().tap();
  await openChannel(alice, 'general');
  await expect(text(alice, `In one ${tag}`)).toBeVisible({ timeout: 30_000 });
  await expect(text(alice, 'Bob One').first()).toBeVisible();
  await expect(text(alice, 'Bob')).not.toBeVisible();
});

test('a ban can end all invites, on both servers', async ({ phones: { alice, bob } }) => {
  test.setTimeout(420_000);
  // The first Space gets a second server, and an invite that ends by itself.
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Space info and members').first().tap();
  await tap(alice, 'Hub settings');
  await addBackupHub(alice, HUBS[1]);
  await closeSheet(alice);
  await showChannels(alice);
  await text(alice, 'Invite').first().tap();
  await tap(alice, 'Invites that end');
  await tap(alice, 'Create invite that ends');
  await expect(text(alice, 'Invite created.')).toBeVisible({ timeout: 30_000 });
  await tapInSheet(alice, alice.screen.getByLabel(/^Copy invite\. Ends/).first());
  await closeSheet(alice);
  // What the button copied, seen in the owner's own form.
  await form(alice, 'Join Space');
  await field(alice, 0).tap();
  adb(alice, 'shell', 'input keyevent KEYCODE_PASTE');
  await expect.poll(() => field(alice, 1).getText()).toMatch(/[0-9a-f]{24}/);
  const ends = { id: invites[first].id, code: /[0-9a-f]{24}/.exec(await field(alice, 1).getText())![0] };
  expect(ends.code).not.toBe(invites[first].code);
  await closeSheet(alice);
  // The second server copies the Space within a minute.
  await wait(75);

  await askBan(alice, first, 'Bob One');
  await text(alice, 'End all invites and make a new link.').tap();
  await tap(alice, 'Ban member', true);
  await expect(text(alice, 'Member banned, and the old invites don’t work any more.')).toBeVisible({ timeout: 45_000 });
  await closeSheet(alice);
  const old = invites[first];
  invites[first] = await readInvite(alice);
  expect(invites[first].code).not.toBe(old.code);
  await wait(75);
  // The phone still has the banned account, so these say nothing about the invites alone. The last test does.
  for (const invite of [old, ends, invites[first]]) for (const hub of HUBS) {
    await join(bob, invite, [hub]);
    await refused(bob);
    await closeSheet(bob);
  }
  Object.assign(invites, { old, ends });
});

test('with a new account only the new invite works, and the other Space forgets nobody', async ({ phones: { alice, bob } }) => {
  test.setTimeout(420_000);
  emptyPhone(bob);
  await bob.launchApp(APP);
  await createAccount(bob, 'Robin');
  for (const invite of [invites.old, invites.ends]) for (const hub of HUBS) {
    await join(bob, invite, [hub]);
    await refused(bob);
    await closeSheet(bob);
  }
  await join(bob, invites[first], HUBS);
  await expect(text(bob, '2 members')).toBeVisible({ timeout: 45_000 });
  await openChannel(bob, 'general');
  await send(bob, `New here ${tag}`);
  await openTab(alice, 'Spaces');
  await showChannels(alice);
  await text(alice, first).first().tap();
  await openChannel(alice, 'general');
  await expect(text(alice, `New here ${tag}`)).toBeVisible({ timeout: 45_000 });
});
