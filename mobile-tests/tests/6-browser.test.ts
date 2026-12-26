import { execFileSync, type ChildProcess } from 'node:child_process';
import { mkdtempSync, renameSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { type BrowserContext, type Page } from 'playwright';
import { APP, expect, test, type Phone } from './support/phones';
import { linkBrowser, open, openLinkedDevices, PORT, servePage, until } from './support/browser';
import { adb, enterPin, lock, openTab, send, servers, text, unlock } from './support/haydn';

// Needs the private chat from 1-chat.test.ts, and web/vendor from core/scripts/build_web_coppice.sh.
test.describe.configure({ mode: 'serial' });

const tag = Date.now().toString(36).slice(-4);
let server: ChildProcess;
let profile: string;
let browser: BrowserContext;
let page: Page;

test.beforeAll(async ({ phones: { alice } }) => {
  await openTab(alice, 'You');
  await expect(text(alice, 'My card')).toBeVisible();
  test.skip(!(await text(alice, 'Linked devices & browsers').first().isVisible()), 'the app was built without haydn.linkedBrowser=true');
  expect(await fetch(`http://localhost:${PORT}/`).then(() => true, () => false), `port ${PORT} is in use`).toBe(false);
  server = servePage();
  profile = mkdtempSync(join(tmpdir(), 'haydn-browser-'));
  // The phone's link names the relay as an emulator sees it.
  browser = await open(profile);
  page = browser.pages()[0];
  await expect.poll(() => page.goto(`http://localhost:${PORT}/`).then(() => true, () => false)).toBe(true);
});

test.afterAll(async () => {
  await browser?.close();
  server?.kill();
  if (profile) rmSync(profile, { recursive: true, force: true });
});

const shows = (value: string) => () => page.locator('#messages').getByText(value, { exact: true }).isVisible();

test('a browser links with approval on the phone', ({ phones: { alice } }) => linkBrowser(alice, page));

test('the browser reads and sends, and survives a reload', async ({ phones: { alice, bob } }) => {
  await openTab(alice, 'Chats');
  await openTab(bob, 'Chats');
  await text(bob, 'Alice').first().tap();
  await page.locator('#chats button', { hasText: 'Bob' }).first().click();

  await send(bob, `To browser ${tag}`);
  await until(shows(`To browser ${tag}`));
  await page.getByLabel('Message', { exact: true }).fill(`From browser ${tag}`);
  await page.keyboard.press('Enter');
  await expect(text(bob, `From browser ${tag}`)).toBeVisible();
  await until(async () => /Sent/.test(await page.locator('#messages li', { hasText: `From browser ${tag}` }).innerText()));

  await page.reload();
  await until(() => page.getByText('Connected to your phone').isVisible());
  await page.locator('#chats button', { hasText: 'Bob' }).first().click();
  await until(shows(`From browser ${tag}`));
  expect(await page.locator('#messages li', { hasText: `From browser ${tag}` }).count()).toBe(1);
  if (process.env.HAYDN_SHOTS) await page.screenshot({ path: join(process.env.HAYDN_SHOTS, 'web.png') });
  // Linking a browser must not make Bob's phone think Alice changed phones.
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
});

test('a second tab waits until the first one closes', async ({ phones: { bob } }) => {
  const second = await browser.newPage();
  await second.goto(`http://localhost:${PORT}/`);
  await until(() => second.getByText('Haydn is open in another tab').isVisible());
  await send(bob, `First tab ${tag}`);
  await until(shows(`First tab ${tag}`));
  await page.close();
  page = second;
  await until(() => page.getByText('Connected to your phone').isVisible(), 60_000);
  await page.locator('#chats button', { hasText: 'Bob' }).first().click();
  await until(shows(`First tab ${tag}`));
});

for (const how of ['in the background', 'locked', 'closed'] as const) test(`with Haydn ${how} the browser goes on or says why not, and nothing is lost or sent twice`, async ({ phones: { alice, bob } }) => {
  test.setTimeout(400_000);
  const [there, written] = [`While ${how} ${tag}`, `Written ${how} ${tag}`];
  const mine = page.locator('#messages li', { hasText: written });
  const away = () => page.getByText('Can’t reach your phone. Open Haydn on it.').isVisible();
  await openTab(alice, 'Chats');
  if (how === 'locked') lock(alice);
  else if (how === 'closed') adb(alice, 'shell', 'am', 'force-stop', APP);
  else adb(alice, 'shell', 'input keyevent KEYCODE_HOME');
  try {
    // What the page knows from before lasts for half a minute.
    await new Promise((next) => setTimeout(next, 45_000));
    const reachable = !(await away());
    console.log(`Browser seen in state "${how}": ${reachable ? 'goes on' : 'says that the phone is away'}`);
    if (how !== 'locked') expect(reachable).toBe(how === 'in the background');
    await send(bob, there);
    await page.getByLabel('Message', { exact: true }).fill(written);
    await page.keyboard.press('Enter');
    await until(shows(written));
    if (reachable) {
      await until(shows(there), 60_000);
      await expect(text(bob, written)).toBeVisible({ timeout: 60_000 });
    } else {
      await new Promise((next) => setTimeout(next, 30_000));
      expect(await shows(there)()).toBe(false);
      expect(await mine.innerText()).not.toMatch(/Sent/);
      expect(await text(bob, written).count()).toBe(0);
    }
  } finally {
    if (how === 'locked') await unlock(alice); else await alice.launchApp(APP);
  }
  await until(() => page.getByText('Connected to your phone').isVisible(), 90_000);
  await until(shows(there), 60_000);
  await expect(text(bob, written)).toBeVisible({ timeout: 60_000 });
  await until(async () => /Sent/.test(await mine.innerText()), 60_000);
  expect(await mine.count()).toBe(1);
  expect(await text(bob, written).count()).toBe(1);
});

test('two browsers work at once', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  const folder = mkdtempSync(join(tmpdir(), 'haydn-browser2-'));
  const other = await open(folder);
  try {
    const second = other.pages()[0];
    await second.goto(`http://localhost:${PORT}/`);
    await linkBrowser(alice, second, 'Other browser');
    await second.locator('#chats button', { hasText: 'Bob' }).first().click();
    await openTab(bob, 'Chats');
    await text(bob, 'Alice').first().tap();
    const both = [page, second];
    const seen = async (value: string) => { for (const each of both) await until(() => each.locator('#messages').getByText(value, { exact: true }).isVisible(), 60_000); };
    await send(bob, `To both ${tag}`);
    await seen(`To both ${tag}`);
    for (const [i, each] of both.entries()) {
      await each.getByLabel('Message', { exact: true }).fill(`From browser ${i + 1} ${tag}`);
      await each.keyboard.press('Enter');
      await expect(text(bob, `From browser ${i + 1} ${tag}`)).toHaveCount(1);
      await seen(`From browser ${i + 1} ${tag}`);
    }
    // Removing one leaves the other one alone.
    await openLinkedDevices(alice);
    await alice.screen.getByLabel('Remove Other browser').tap();
    await text(alice, 'Remove').last().tap();
    await enterPin(alice, () => text(alice, 'Device removed.').isVisible());
    await until(() => second.getByLabel('Link from your phone').isVisible(), 60_000);
    await send(bob, `Only one ${tag}`);
    await until(shows(`Only one ${tag}`));
  } finally {
    await other.close();
    rmSync(folder, { recursive: true, force: true });
  }
});

test('removing the browser on the phone cuts it off', async ({ phones: { alice, bob } }) => {
  await openLinkedDevices(alice);
  // The phone must recognize itself, and never offer to remove itself.
  await expect(text(alice, 'Android phone')).toBeVisible();
  expect(await alice.screen.getByLabel('Remove Android phone').isVisible()).toBe(false);
  // More than one when an earlier run stopped halfway.
  const remove = alice.screen.getByLabel('Remove Test browser').first();
  for (let i = 0; i < 5 && await remove.isVisible(); i++) {
    await remove.tap();
    await expect(text(alice, /^Remove this device/)).toBeVisible();
    await text(alice, 'Remove').last().tap();
    await enterPin(alice, () => text(alice, 'Device removed.').isVisible());
  }
  await expect(text(alice, '1 of 15')).toBeVisible();
  await openTab(alice, 'Chats');
  // The page is open, so it is told right away and shows nothing of the chats any more.
  await until(() => page.getByLabel('Link from your phone').isVisible(), 60_000);
  await send(bob, `After removal ${tag}`);
  await text(alice, 'Bob').first().tap();
  await expect(text(alice, `After removal ${tag}`)).toBeVisible();
  expect(await shows(`After removal ${tag}`)()).toBe(false);
  expect(await page.locator('#chats button').count()).toBe(0);
});

test('unlinking in the browser removes it for good', async ({ phones: { alice } }) => {
  await linkBrowser(alice, page);
  await page.getByRole('button', { name: /^Unlink/ }).first().click();
  await page.locator('#forgetDialog button[value=yes]').click();
  await until(() => page.getByLabel('Link from your phone').isVisible());
  await page.reload();
  await until(() => page.getByLabel('Link from your phone').isVisible());
  expect(await page.locator('#chats button').count()).toBe(0);
});

test('a server from a backup hears that a browser was linked and removed since', async ({ phones: { alice, bob } }) => {
  test.setTimeout(400_000);
  const program = join(process.env.HAYDN_BIN ?? join(__dirname, '../../../haydn-nodes/target/release'), 'haydn-relay');
  const data = join(__dirname, '../.run/relay-data');
  const home = mkdtempSync(join(tmpdir(), 'haydn-server-backup-'));
  const key = execFileSync(program, ['backup-key', join(home, 'secret')], { encoding: 'utf8' }).trim().split('=')[1];
  const run = (...args: string[]) => execFileSync(program, args, {
    encoding: 'utf8', env: { ...process.env, HAYDN_BACKUP_DIR: join(home, 'backups'), HAYDN_BACKUP_KEY: key, HAYDN_MIN_FREE_DISK_MB: '1' },
  });
  try {
    run('backup', '--data-dir', data, '--once');
    await linkBrowser(alice, page, 'Since backup');
    await openLinkedDevices(alice);
    await alice.screen.getByLabel('Remove Since backup').first().tap();
    await text(alice, 'Remove').last().tap();
    await enterPin(alice, () => text(alice, 'Device removed.').isVisible());
    await until(() => page.getByLabel('Link from your phone').isVisible(), 60_000);

    servers('stop', 'relay');
    renameSync(data, join(home, 'lost'));
    run('restore', '--secret', join(home, 'secret'), '--to', join(home, 'restored'), '--replace', data);
    servers('servers');

    // Bob's phone asks this server which devices Alice has, and gets the list from before.
    for (const [phone, other] of [[alice, 'Bob'], [bob, 'Alice']] as const) { await openTab(phone, 'Chats'); await text(phone, other).first().tap(); }
    await send(bob, `Server is back ${tag}`);
    await expect(text(alice, `Server is back ${tag}`)).toHaveCount(1, { timeout: 90_000 });
    await send(alice, `Good ${tag}`);
    await expect(text(bob, `Good ${tag}`)).toHaveCount(1, { timeout: 60_000 });
    await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
    // Another browser can be linked, and the one from before stays away.
    await linkBrowser(alice, page, 'After restore');
    await openLinkedDevices(alice);
    await expect(text(alice, 'Since backup')).not.toBeVisible();
    await page.locator('#chats button', { hasText: 'Bob' }).first().click();
    await send(bob, `To the new one ${tag}`);
    await until(shows(`To the new one ${tag}`), 60_000);
    await alice.screen.getByLabel('Remove After restore').first().tap();
    await text(alice, 'Remove').last().tap();
    await enterPin(alice, () => text(alice, 'Device removed.').isVisible());
  } finally {
    servers('servers');
    rmSync(home, { recursive: true, force: true });
  }
});
