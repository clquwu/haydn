import { spawnSync } from 'node:child_process';
import { join } from 'node:path';
import { expect, test } from './support/phones';
import { fill, joinSpace, openChannel, openTab, send, servers, text, tapAdd } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, to reach its hub settings.
const hubs = ['http://10.0.2.2:8788', 'http://10.0.2.2:8789'];
const space = `Two hubs ${Date.now().toString(36).slice(-4)}`;
const stored = (hub: 'space' | 'space2', message: string) =>
  spawnSync('grep', ['-rq', message, join(__dirname, `../.run/${hub}-data/spaces`, id)]).status === 0;
let id = '';

test.describe.configure({ mode: 'serial' });
test.afterAll(() => { for (const name of ['space', 'space2']) servers('resume', name); });

test('a Space keeps working when its first hub goes down', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await openTab(alice, 'Spaces');
  await alice.screen.getByLabel('Space info and members').first().tap();
  await tapBelow(text(alice, 'Hub settings').first(), alice);
  const save = text(alice, 'Save hub addresses');
  for (let i = 0; i < 4 && !(await save.isVisible()); i++) await alice.screen.swipe('up');
  await fill(alice.screen.getByRole('textfield').last(), hubs.join('\n'));
  await alice.screen.keyboard.hide();
  await save.tap();

  // The sheet is scrolled down, so its close button is out of sight.
  for (let i = 0; i < 3 && await alice.screen.getByLabel('Drag handle').isVisible(); i++) {
    await alice.screen.pressButton('BACK');
    await new Promise((done) => setTimeout(done, 1_000));
  }
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), space);
  await fill(alice.screen.getByRole('textfield').last(), hubs[0]);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  // Waits for the invite, so the new Space is the open one.
  id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await alice.screen.getByLabel('Close sheet').first().tap();
  // Without the second hub in the link, Bob's phone would ask him before it uses that one.
  await joinSpace(bob, space, `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(hubs[0])}&hub2=${encodeURIComponent(hubs[1])}`);
  await expect(text(alice, '2 hubs')).toBeVisible();
  await openChannel(alice, 'general');
  await openChannel(bob, 'general');
  await send(alice, 'Before the hub went down');
  await expect(text(bob, 'Before the hub went down')).toBeVisible();

  // The owner's phone copies the Space to the second hub by itself, within a minute.
  await expect.poll(() => stored('space2', 'Before the hub went down'), { timeout: 80_000 }).toBe(true);
  servers('pause', 'space');

  await send(alice, 'Still here');
  await expect(text(bob, 'Still here')).toBeVisible({ timeout: 45_000 });
  await expect(text(bob, 'Before the hub went down')).toBeVisible();
  await send(bob, 'Me too');
  await expect(text(alice, 'Me too')).toBeVisible({ timeout: 45_000 });
});

test('nothing sent meanwhile is lost when the first hub returns', async ({ phones: { alice, bob } }) => {
  servers('resume', 'space');
  await send(alice, 'The first hub is back');
  await expect(text(bob, 'The first hub is back')).toBeVisible({ timeout: 30_000 });
  // Both phones go back to the first hub and bring along what it missed.
  for (const message of ['Still here', 'Me too', 'The first hub is back']) {
    await expect.poll(() => stored('space', message), { timeout: 40_000 }).toBe(true);
  }
  servers('pause', 'space2');
  await send(bob, 'On the first hub again');
  await expect(text(alice, 'On the first hub again')).toBeVisible({ timeout: 40_000 });
  for (const phone of [alice, bob]) {
    for (const message of ['Before the hub went down', 'Still here', 'Me too', 'The first hub is back']) {
      await expect(text(phone, message)).toHaveCount(1);
    }
  }
});

async function tapBelow(row: ReturnType<typeof text>, phone: Parameters<typeof send>[0]) {
  for (let i = 0; i < 6 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  await row.tap();
}
