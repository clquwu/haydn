import { spawn, spawnSync, type ChildProcess } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { expect, test, type Phone } from './support/phones';
import { fill, joinSpace, openChannel, openTab, send, servers, tapAdd, text } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, to reach its hub settings. The third hub is this test's own.
const hubs = ['http://10.0.2.2:8788', 'http://10.0.2.2:8789', 'http://10.0.2.2:8798'];
const tag = Date.now().toString(36).slice(-4);
const space = `Three hubs ${tag}`;
const folder = mkdtempSync(join(tmpdir(), 'haydn-third-hub-'));
const run = join(__dirname, '../.run');
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const stored = (data: string, message: string) => spawnSync('grep', ['-rq', message, join(data, 'spaces', id)]).status === 0;
let id = '';
let third: ChildProcess | undefined;

async function tapBelow(phone: Phone, label: string) {
  const row = text(phone, label).first();
  for (let i = 0; i < 8 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  await row.tap();
}

test.beforeAll(() => {
  third = spawn(join(process.env.HAYDN_BIN ?? join(__dirname, '../../../haydn-nodes/target/release'), 'haydn-space-node'), [
    '--listen', '127.0.0.1:8798', '--public-origin', hubs[2], '--data-dir', folder, '--operator', 'Haydn-Test-third',
  ], { stdio: 'ignore' });
});
test.afterAll(() => {
  for (const name of ['space', 'space2']) servers('resume', name);
  third?.kill();
  rmSync(folder, { recursive: true, force: true });
});

test('what is written on the second and third hub is there once the first is back', async ({ phones: { alice, bob } }) => {
  test.setTimeout(600_000);
  await openTab(alice, 'Spaces');
  await alice.screen.getByLabel('Space info and members').first().tap();
  await tapBelow(alice, 'Hub settings');
  const save = text(alice, 'Save hub addresses');
  for (let i = 0; i < 4 && !(await save.isVisible()); i++) await alice.screen.swipe('up');
  await fill(alice.screen.getByRole('textfield').last(), hubs.join('\n'));
  await alice.screen.keyboard.hide();
  await save.tap();
  for (let i = 0; i < 3 && await alice.screen.getByLabel('Drag handle').isVisible(); i++) { await alice.screen.pressButton('BACK'); await wait(1); }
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
  await expect(text(alice, '3 hubs')).toBeVisible({ timeout: 30_000 });
  await joinSpace(bob, space, `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(hubs[0])}&hub2=${encodeURIComponent(hubs[1])}&hub3=${encodeURIComponent(hubs[2])}`);
  for (const phone of [alice, bob]) await openChannel(phone, 'general');
  await send(alice, `On the first ${tag}`);
  await expect(text(bob, `On the first ${tag}`)).toBeVisible();
  for (const data of [join(run, 'space2-data'), folder]) await expect.poll(() => stored(data, `On the first ${tag}`), { timeout: 100_000 }).toBe(true);

  servers('pause', 'space');
  await send(bob, `On the second ${tag}`);
  await expect(text(alice, `On the second ${tag}`)).toBeVisible({ timeout: 60_000 });
  servers('pause', 'space2');
  await send(bob, `On the third ${tag}`);
  await expect(text(alice, `On the third ${tag}`)).toBeVisible({ timeout: 90_000 });

  servers('resume', 'space');
  await wait(5);
  servers('resume', 'space2');
  for (const message of ['On the second', 'On the third']) {
    await expect.poll(() => stored(join(run, 'space-data'), `${message} ${tag}`), { timeout: 150_000 }).toBe(true);
  }
  // Whoever brought the others' posts looks again after a minute, and only then goes back to the first hub.
  await wait(20);
  for (const phone of [alice, bob]) for (const message of ['On the first', 'On the second', 'On the third']) {
    await expect(text(phone, `${message} ${tag}`)).toHaveCount(1, { timeout: 120_000 });
  }
});
