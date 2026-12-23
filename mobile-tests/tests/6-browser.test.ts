import { spawn, type ChildProcess } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { chromium, type BrowserContext, type Page } from 'playwright';
import { expect, test, type Phone } from './support/phones';
import { adb, enterPin, openTab, send, text } from './support/haydn';

// Needs the private chat from 1-chat.test.ts, and web/vendor from core/scripts/build_web_coppice.sh.
test.describe.configure({ mode: 'serial' });

const PORT = 8790;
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
  server = spawn('python3', ['-m', 'http.server', String(PORT), '--bind', '127.0.0.1', '--directory', join(__dirname, '../../web')], { stdio: 'ignore' });
  profile = mkdtempSync(join(tmpdir(), 'haydn-browser-'));
  // The phone's link names the relay as an emulator sees it.
  browser = await chromium.launchPersistentContext(profile, {
    // Another Chromium than the one Playwright downloads for itself.
    executablePath: process.env.HAYDN_CHROMIUM || undefined,
    args: ['--host-resolver-rules=MAP 10.0.2.2 127.0.0.1'],
    viewport: { width: 1100, height: 760 },
    screen: { width: 1100, height: 760 },
  });
  page = browser.pages()[0];
  await expect.poll(() => page.goto(`http://localhost:${PORT}/`).then(() => true, () => false)).toBe(true);
});

test.afterAll(async () => {
  await browser?.close();
  server?.kill();
  if (profile) rmSync(profile, { recursive: true, force: true });
});

const until = (check: () => Promise<boolean>, timeout = 30_000) => expect.poll(check, { timeout }).toBe(true);
const shows = (value: string) => () => page.locator('#messages').getByText(value, { exact: true }).isVisible();

async function openLinkedDevices(phone: Phone) {
  await openTab(phone, 'You');
  await text(phone, 'Linked devices & browsers').first().tap();
}

/** The link screen blocks screenshots, so paste the copied link into the chat search to read it. */
async function copiedLink(phone: Phone) {
  await phone.screen.getByLabel('Close sheet').first().tap();
  await openTab(phone, 'Chats');
  await text(phone, 'Search chats & messages').tap();
  await phone.screen.getByRole('textfield').last().tap();
  adb(phone, 'shell', 'input keyevent KEYCODE_PASTE');
  let link = '';
  await until(async () => {
    link = /haydn:\/\/link\/[^\s"\\]+/.exec(JSON.stringify(await phone.screen.viewTree()))?.[0] ?? '';
    return link !== '';
  }, 10_000);
  await phone.screen.getByRole('textfield').last().fill('');
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  return link;
}

async function linkBrowser(alice: Phone) {
  await openLinkedDevices(alice);
  // A code from an earlier run stays valid for five minutes.
  if (await text(alice, 'Cancel').isVisible()) await text(alice, 'Cancel').tap();
  await text(alice, 'Link browser or device').tap();
  await enterPin(alice, () => text(alice, 'Copy link').isVisible());
  await text(alice, 'Copy link').tap();
  const link = await copiedLink(alice);

  await page.getByLabel('Link from your phone').fill(link);
  await page.getByLabel('Name shown on your phone').fill('Test browser');
  await page.getByRole('button', { name: 'Link browser' }).click();
  await until(() => page.getByText('Now approve this browser').isVisible());
  const id = /ID is ([0-9a-f ]+)\./.exec(await page.locator('#linkStatus').innerText())![1];

  await openLinkedDevices(alice);
  await until(async () => {
    if (await text(alice, 'Check for request').isVisible()) await text(alice, 'Check for request').tap();
    return text(alice, 'Test browser').isVisible();
  });
  await expect(text(alice, `ID · ${id}`)).toBeVisible();
  await text(alice, 'Approve').last().tap();
  await enterPin(alice, () => page.locator('#app').isVisible());
  await until(() => page.getByText('Connected to your phone').isVisible());
}

test('a browser links with approval on the phone', ({ phones: { alice } }) => linkBrowser(alice));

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
  await linkBrowser(alice);
  await page.getByRole('button', { name: /^Unlink/ }).first().click();
  await page.locator('#forgetDialog button[value=yes]').click();
  await until(() => page.getByLabel('Link from your phone').isVisible());
  await page.reload();
  await until(() => page.getByLabel('Link from your phone').isVisible());
  expect(await page.locator('#chats button').count()).toBe(0);
});
