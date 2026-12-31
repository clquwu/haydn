import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, addBackupHub, fill, joinSpace, openChannel, openTab, servers, tapAdd, tapInSheet, text } from './support/haydn';

// Needs Alice and Bob from 1-chat.test.ts. Makes a Space of its own on two servers, and gives it away.
const FIRST = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const SECOND = process.env.HAYDN_HUB2_URL ?? 'http://10.0.2.2:8789';
const tag = Date.now().toString(36).slice(-4);
const club = `Given ${tag}`;
let id = '';

/** What each of the two servers has written down about the Space, for when they don't agree. */
const both = () => ['space', 'space2'].map((hub) => {
  const file = join(__dirname, '../.run', `${hub}-data/spaces`, id, 'meta.json');
  if (!existsSync(file)) return `${hub}: not there`;
  const { manifest, members, changes } = JSON.parse(readFileSync(file, 'utf8'));
  return `${hub}: ${JSON.stringify({ name: manifest?.name, revision: manifest?.manifest_revision, owner: manifest?.founder_account_hex, admins: manifest?.admin_accounts, members, changes })}`;
}).join('\nHANDOVER ');

/** Who owns the Space, as one of the two servers has written it down. */
const ownerOn = (hub: 'space' | 'space2'): string =>
  JSON.parse(readFileSync(join(__dirname, '../.run', `${hub}-data/spaces`, id, 'meta.json'), 'utf8')).manifest.founder_account_hex;

test.describe.configure({ mode: 'serial' });
test.afterAll(() => servers('servers'));

async function tap(phone: Phone, label: string | RegExp, last = false) {
  await tapInSheet(phone, last ? text(phone, label).last() : text(phone, label).first());
}
async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}
async function openInfo(phone: Phone, section?: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Space info and members').first().tap();
  await expect(text(phone, 'Members').first()).toBeVisible();
  if (section) await tap(phone, section);
}
/** Up to the question that asks again, whose button is the last one. */
async function askToGive(from: Phone, to: string) {
  await openChannel(from, 'general');
  await openInfo(from, 'Members');
  await tap(from, to);
  await tap(from, 'Transfer ownership');
  await expect(text(from, 'Cancel')).toBeVisible();
}
async function give(from: Phone, to: string) {
  await askToGive(from, to);
  await tap(from, 'Transfer ownership', true);
  await expect(text(from, 'Ownership transferred.')).toBeVisible({ timeout: 90_000 });
  await closeSheet(from);
}
async function mayRename(phone: Phone) {
  await openInfo(phone);
  const may = await text(phone, 'Name and icon').first().isVisible();
  await closeSheet(phone);
  return may;
}
async function rename(phone: Phone, name: string) {
  await openInfo(phone, 'Name and icon');
  await fill(phone.screen.getByLabel('Space name'), name);
  await phone.screen.keyboard.hide();
  await tap(phone, 'Save Space');
  await expect(text(phone, 'Space saved.')).toBeVisible({ timeout: 45_000 });
  await closeSheet(phone);
}
async function shows(phone: Phone, name: string, timeout = 90_000) {
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await expect(text(phone, name).first()).toBeVisible({ timeout });
  await openChannel(phone, 'general');
}

test('a Space on two servers has two people', async ({ phones: { alice, bob } }) => {
  test.setTimeout(260_000);
  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), club);
  await fill(alice.screen.getByRole('textfield').last(), FIRST);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await alice.screen.getByLabel('Close Invite people').tap();
  await openTab(bob, 'Spaces');
  await joinSpace(bob, club, `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(FIRST)}`);
  await openChannel(bob, 'general');

  await openChannel(alice, 'general');
  await openInfo(alice, 'Hub settings');
  await addBackupHub(alice, SECOND);
  await closeSheet(alice);
  const question = text(bob, 'Use another server?');
  // Not asked if a Space of an earlier test is on that server.
  if (await expect(question).toBeVisible({ timeout: 60_000 }).then(() => true, () => false)) await text(bob, 'Use it').tap();
  await expect.poll(() => existsSync(join(__dirname, '../.run/space2-data/spaces', id)), { timeout: 80_000 }).toBe(true);
});

test('a Space given away while a server is off belongs to the new owner there too, once it is back', async ({ phones: { alice, bob } }) => {
  test.setTimeout(1_200_000);
  servers('stop', 'space2');
  await give(alice, 'Bob');
  servers('servers');
  await openChannel(bob, 'general');
  await expect.poll(() => mayRename(bob), { timeout: 120_000, intervals: [5_000] }).toBe(true);
  // Time for the phones to tell the other server, which has to do it alone then.
  await new Promise((done) => setTimeout(done, 90_000));
  servers('stop', 'space');
  try {
    await expect.poll(() => rename(bob, `Knows ${tag}`).then(() => true, async () => {
      await closeSheet(bob).catch(() => {});
      return false;
    }), { timeout: 200_000, intervals: [10_000] }).toBe(true);
  } finally {
    servers('servers');
  }
  await shows(alice, `Knows ${tag}`);
  await give(bob, 'Alice');
  await openChannel(alice, 'general');
  try {
    await expect.poll(() => mayRename(alice), { timeout: 120_000, intervals: [5_000] }).toBe(true);
    // Her phone brings the name to the first server.
    await shows(alice, `Knows ${tag}`, 300_000);
  } catch (e) { console.log(`HANDOVER ${both()}`); throw e; }
});

test('the new owner changes settings on both servers, the old one can’t', async ({ phones: { alice, bob } }) => {
  test.setTimeout(800_000);
  await give(alice, 'Bob');
  await openChannel(bob, 'general');
  await expect.poll(() => mayRename(bob), { timeout: 120_000, intervals: [5_000] }).toBe(true);
  expect(await mayRename(alice)).toBe(false);
  await rename(bob, `Bobs ${tag}`);
  await shows(alice, `Bobs ${tag}`);
  // Both know it after a start too. The app once took the former owner again then.
  for (const phone of [alice, bob]) {
    adb(phone, 'shell', 'am', 'force-stop', APP);
    await phone.launchApp(APP);
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
  }
  await new Promise((done) => setTimeout(done, 25_000));
  expect(await mayRename(alice)).toBe(false);
  expect(await mayRename(bob)).toBe(true);
  await rename(bob, `Again ${tag}`);
  await shows(alice, `Again ${tag}`);
  // The other server has to know the new owner too.
  servers('stop', 'space');
  try {
    await expect.poll(() => rename(bob, `Alone ${tag}`).then(() => true, async () => {
      await closeSheet(bob).catch(() => {});
      return false;
    }), { timeout: 200_000, intervals: [10_000] }).toBe(true);
  } finally {
    servers('servers');
  }
  // Bob's phone brings it to the first server with its next round, which can be more than a minute away.
  const back = Date.now();
  await shows(alice, `Alone ${tag}`, 300_000).catch((e) => { console.log(`HANDOVER ${both()}`); throw e; });
  console.log(`HANDOVER the first server had the new name ${Math.round((Date.now() - back) / 1_000)} s after it was back`);
});

test('giving a Space away goes on after the app was closed in the middle', async ({ phones: { alice, bob } }) => {
  test.setTimeout(600_000);
  for (const waitMs of [150, 400, 900, 1_800, 3_500]) {
    await askToGive(bob, 'Alice');
    await tap(bob, 'Transfer ownership', true);
    await new Promise((done) => setTimeout(done, waitMs));
    const wasDone = await text(bob, 'Ownership transferred.').isVisible();
    adb(bob, 'shell', 'am', 'force-stop', APP);
    await bob.launchApp(APP);
    await openTab(bob, 'Spaces');
    await openChannel(bob, 'general');
    await openChannel(alice, 'general');
    const isAlices = await expect.poll(() => mayRename(alice), { timeout: 60_000, intervals: [5_000] }).toBe(true).then(() => true, () => false);
    console.log(`HANDOVER closed ${waitMs} ms after the tap: ${wasDone ? 'already done' : 'not shown as done'}, ${isAlices ? 'went on' : 'had not begun'}`);
    if (!isAlices) {
      // Nothing was sent yet, so nothing may have changed.
      expect(await mayRename(bob)).toBe(true);
      continue;
    }
    expect(await mayRename(bob)).toBe(false);
    await rename(alice, `Back ${tag}`);
    await shows(bob, `Back ${tag}`);
    return;
  }
  throw new Error('The Space was never given away');
});

test('a first server that was off hears of the new owner from the old one', async ({ phones: { alice, bob } }) => {
  test.setTimeout(1_200_000);
  try {
    // The second server may not know yet that the Space is Alice's again. It would say that it is Bob's already.
    await expect.poll(() => ownerOn('space2') === ownerOn('space'), { timeout: 300_000, intervals: [5_000] }).toBe(true);
    const beforeOwner = ownerOn('space');
    adb(bob, 'shell', 'am', 'force-stop', APP);
    servers('stop', 'space');
    await give(alice, 'Bob');
    const nextOwner = ownerOn('space2');
    expect(nextOwner).not.toBe(beforeOwner);
    // Restart Alice so the handover note has to come from disk.
    adb(alice, 'shell', 'am', 'force-stop', APP);
    await alice.launchApp(APP);
    await openTab(alice, 'Spaces');
    await openChannel(alice, 'general');
    servers('servers');
    const back = Date.now();
    await expect.poll(() => ownerOn('space'), { timeout: 300_000, intervals: [5_000] }).toBe(nextOwner);
    console.log(`HANDOVER the first server heard of the new owner from the old one ${Math.round((Date.now() - back) / 1_000)} s after it was back`);
    await bob.launchApp(APP);
    await openTab(bob, 'Spaces');
    await openChannel(bob, 'general');
    await expect.poll(() => mayRename(bob), { timeout: 120_000, intervals: [5_000] }).toBe(true);
    await rename(bob, `First ${tag}`);
    await shows(alice, `First ${tag}`, 300_000);
  } catch (e) {
    console.log(`HANDOVER ${both()}`);
    throw e;
  } finally {
    servers('servers');
  }
});

test('a first server that was off hears of the new owner from the new one', async ({ phones: { alice, bob } }) => {
  test.setTimeout(800_000);
  const beforeOwner = ownerOn('space');
  try {
    servers('stop', 'space');
    await give(bob, 'Alice');
    const nextOwner = ownerOn('space2');
    expect(nextOwner).not.toBe(beforeOwner);
    // Stop Bob before the first server comes back, so Alice's phone has to bring the proof.
    adb(bob, 'shell', 'am', 'force-stop', APP);
    await openChannel(alice, 'general');
    await expect.poll(() => mayRename(alice), { timeout: 120_000, intervals: [5_000] }).toBe(true);
    servers('servers');
    const back = Date.now();
    await expect.poll(() => ownerOn('space'), { timeout: 300_000, intervals: [5_000] }).toBe(nextOwner);
    console.log(`HANDOVER the first server heard of the new owner from the new one ${Math.round((Date.now() - back) / 1_000)} s after it was back`);
    await rename(alice, `Back ${tag}`);
    await bob.launchApp(APP);
    await openTab(bob, 'Spaces');
    await openChannel(bob, 'general');
    await shows(bob, `Back ${tag}`, 300_000);
  } catch (e) {
    console.log(`HANDOVER ${both()}`);
    throw e;
  } finally {
    servers('servers');
  }
});

test('the Space is deleted for both, with one server off', async ({ phones: { alice, bob } }) => {
  test.setTimeout(1_200_000);
  const there = () => existsSync(join(__dirname, '../.run/space2-data/spaces', id));
  servers('stop', 'space2');
  await openInfo(alice, 'Delete Space');
  await expect(text(alice, 'Cancel')).toBeVisible();
  await tap(alice, 'Delete Space', true);
  await expect(text(alice, `“Back ${tag}” was deleted`)).toBeVisible({ timeout: 90_000 });
  await expect(text(alice, /haven’t confirmed it yet/)).toBeVisible();
  await text(alice, 'OK').tap();
  // One server alone can't end it for Bob. The other one is silent and could still have it, so the Space stays and its info says why.
  await expect.poll(async () => {
    await openInfo(bob);
    const said = await expect(text(bob, /^The first server of this Space says that it was deleted/)).toBeVisible({ timeout: 5_000 }).then(() => true, () => false);
    await closeSheet(bob);
    return said;
  }, { timeout: 150_000, intervals: [10_000] }).toBe(true);
  await expect(text(bob, `“Back ${tag}” was deleted`)).not.toBeVisible();

  adb(alice, 'shell', 'am', 'force-stop', APP);
  servers('servers');
  expect(there()).toBe(true);
  // The app asks the server that was off again soon after a start.
  await alice.launchApp(APP);
  try {
    await expect.poll(there, { timeout: 100_000 }).toBe(false);
  } catch (e) { console.log(`HANDOVER ${both()}`); throw e; }
  // Bob's phone asks the others again after a minute, then after twice as long each time.
  await expect(text(bob, `“Back ${tag}” was deleted`)).toBeVisible({ timeout: 600_000 });
  await text(bob, 'OK').tap();
  await expect(text(bob, `Back ${tag}`)).not.toBeVisible();
});
