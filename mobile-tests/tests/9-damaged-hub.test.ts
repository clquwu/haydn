import { spawnSync } from 'node:child_process';
import { chmodSync } from 'node:fs';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, joinSpace, openChannel, openTab, send, servers, tapAdd, text } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, to reach its hub settings.
const hubs = ['http://10.0.2.2:8788', 'http://10.0.2.2:8789'];
const tag = Date.now().toString(36).slice(-4);
const run = join(__dirname, '../.run');
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const stored = (hub: string, message: string) => spawnSync('grep', ['-rq', message, join(run, `${hub}-data/spaces`, id)]).status === 0;
let id = '';

async function tapBelow(phone: Phone, label: string) {
  const row = text(phone, label).first();
  for (let i = 0; i < 8 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  await row.tap();
}

async function openHubSettings(phone: Phone) {
  await phone.screen.keyboard.hide();
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await phone.screen.getByLabel('Space info and members').first().tap();
  await tapBelow(phone, 'Hub settings');
}

async function closeSheets(phone: Phone) {
  for (let i = 0; i < 3 && await phone.screen.getByLabel('Drag handle').isVisible(); i++) { await phone.screen.pressButton('BACK'); await wait(1); }
}

async function saveHubs(phone: Phone, addresses: string[]) {
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await phone.screen.getByLabel('Space info and members').first().tap();
  await tapBelow(phone, 'Hub settings');
  const save = text(phone, 'Save hub addresses');
  for (let i = 0; i < 4 && !(await save.isVisible()); i++) await phone.screen.swipe('up');
  await fill(phone.screen.getByRole('textfield').last(), addresses.join('\n'));
  await phone.screen.keyboard.hide();
  await save.tap();
  for (let i = 0; i < 3 && await phone.screen.getByLabel('Drag handle').isVisible(); i++) { await phone.screen.pressButton('BACK'); await wait(1); }
}

/** As a disk error would: the first server starts, but can't open the messages of #general. */
function damage(on: boolean) {
  servers('stop', 'space');
  chmodSync(join(run, 'space-data/spaces', id, 'channels/general/seg-00000001.log'), on ? 0o000 : 0o600);
  servers('servers');
}
test.afterAll(() => { if (id) damage(false); });

async function newSpace(alice: Phone, bob: Phone, space: string) {
  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), space);
  await fill(alice.screen.getByRole('textfield').last(), hubs[0]);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await alice.screen.getByLabel('Close sheet').first().tap();
  await joinSpace(bob, space, `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(hubs[0])}&hub2=${encodeURIComponent(hubs[1])}`);
  for (const phone of [alice, bob]) await openChannel(phone, 'general');
  await send(alice, `Before ${tag}`);
  await expect(text(bob, `Before ${tag}`)).toBeVisible();
  await expect.poll(() => stored('space2', `Before ${tag}`), { timeout: 100_000 }).toBe(true);

}

test('a Space whose first server lost a channel goes on, and nothing gets lost when the other server is removed', async ({ phones: { alice, bob } }) => {
  test.setTimeout(1_200_000);
  await openTab(alice, 'Spaces');
  await saveHubs(alice, hubs);
  await newSpace(alice, bob, `Damaged ${tag}`);

  // Only the second server gets this one, and the first one comes back unable to read or take anything in the channel.
  servers('stop', 'space');
  await send(alice, `During ${tag}`);
  await expect(text(bob, `During ${tag}`)).toBeVisible({ timeout: 90_000 });
  expect(stored('space2', `During ${tag}`)).toBe(true);
  damage(true);
  await wait(30);

  await openHubSettings(alice);
  const remove = text(alice, 'Remove hub').last();
  for (let i = 0; i < 6 && !(await text(alice, 'Add a backup hub').first().isVisible()); i++) await alice.screen.swipe('up');
  await remove.tap();
  await expect(text(alice, 'Remove hub?')).toBeVisible();
  await text(alice, 'Remove hub').last().tap();
  await expect(text(alice, /was removed, but hasn.t confirmed yet/)).toBeVisible({ timeout: 60_000 });
  // It has the only copy, so it must not delete it.
  await wait(60);
  expect(stored('space2', `During ${tag}`)).toBe(true);
  await closeSheets(alice);

  damage(false);
  // The phone looks after a removed server every half an hour, and when Haydn is opened again.
  adb(alice, 'shell', 'am', 'force-stop', APP);
  await alice.launchApp(APP);
  await expect.poll(() => stored('space', `During ${tag}`), { timeout: 300_000, intervals: [5_000] }).toBe(true);
  // Now it isn't needed any more.
  await expect.poll(() => stored('space2', `During ${tag}`), { timeout: 200_000, intervals: [5_000] }).toBe(false);
  for (const phone of [alice, bob]) {
    adb(phone, 'shell', 'am', 'force-stop', APP);
    await phone.launchApp(APP);
    await openTab(phone, 'Spaces');
    await openChannel(phone, 'general');
    for (const word of ['Before', 'During']) await expect(text(phone, `${word} ${tag}`)).toHaveCount(1, { timeout: 60_000 });
  }
});

test('the owner moves a Space away from a server that lost a channel', async ({ phones: { alice, bob } }) => {
  test.setTimeout(600_000);
  await openTab(alice, 'Spaces');
  await saveHubs(alice, hubs);
  await newSpace(alice, bob, `Moving ${tag}`);
  damage(true);
  await wait(10);
  await send(alice, `Refused ${tag}`);
  await expect(text(alice, /^Not sent/)).toBeVisible({ timeout: 60_000 });

  await openHubSettings(alice);
  await tapBelow(alice, 'Make main hub');
  await expect(text(alice, 'The Space moved. Members follow by themselves.')).toBeVisible({ timeout: 60_000 });
  await closeSheets(alice);
  await openChannel(alice, 'general');
  await text(alice, 'Try again').first().tap();
  await expect(text(bob, `Refused ${tag}`)).toBeVisible({ timeout: 90_000 });
  await send(bob, `Answer ${tag}`);
  await expect(text(alice, `Answer ${tag}`)).toBeVisible({ timeout: 60_000 });
  // What was there before the damage is still there.
  for (const phone of [alice, bob]) await expect(text(phone, `Before ${tag}`)).toHaveCount(1);
});
