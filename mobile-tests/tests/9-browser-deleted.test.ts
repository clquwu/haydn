import { type ChildProcess } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { type BrowserContext } from 'playwright';
import { expect, test } from './support/phones';
import { linkBrowser, open, PORT, servePage, until } from './support/browser';
import { enterPin, openTab, text } from './support/haydn';

// Needs the private chat from 1-chat.test.ts. Deletes Alice's account, so the next run starts with new ones.
let server: ChildProcess | undefined;
let browser: BrowserContext | undefined;
const profile = mkdtempSync(join(tmpdir(), 'haydn-browser-'));

test.afterAll(async () => {
  await browser?.close();
  server?.kill();
  rmSync(profile, { recursive: true, force: true });
});

test('deleting the account clears the chats from an open browser', async ({ phones: { alice } }) => {
  test.setTimeout(300_000);
  await openTab(alice, 'You');
  await expect(text(alice, 'My card')).toBeVisible();
  test.skip(!(await text(alice, 'Linked devices & browsers').first().isVisible()), 'the app was built without haydn.linkedBrowser=true');
  server = servePage();
  browser = await open(profile);
  const page = browser.pages()[0];
  await expect.poll(() => page.goto(`http://localhost:${PORT}/`).then(() => true, () => false)).toBe(true);
  await linkBrowser(alice, page);
  await until(() => page.locator('#chats button', { hasText: 'Bob' }).first().isVisible());

  await openTab(alice, 'You');
  const deletion = text(alice, 'Delete account').first();
  for (let i = 0; i < 8 && !(await deletion.isVisible()); i++) await alice.screen.swipe('up');
  await deletion.tap();
  await expect(text(alice, 'What stays')).toBeVisible();
  const sure = text(alice, 'Delete my account').first();
  for (let i = 0; i < 8 && !(await sure.isVisible()); i++) await alice.screen.swipe('up');
  const spaces = text(alice, /^Delete (this Space|these \d+ Spaces) too$/).first();
  if (await spaces.isVisible()) await spaces.tap();
  await sure.tap();
  await text(alice, 'Delete for good').tap();
  await enterPin(alice, () => text(alice, /^Deleting your account$|^Create account$/).first().isVisible());
  await expect(text(alice, 'Create account')).toBeVisible({ timeout: 120_000 });
  await until(() => page.getByLabel('Link from your phone').isVisible(), 60_000);
  expect(await page.locator('#chats button').count()).toBe(0);
});
