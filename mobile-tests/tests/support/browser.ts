import { spawn } from 'node:child_process';
import { join } from 'node:path';
import { chromium, type Page } from 'playwright';
import { expect, type Phone } from './phones';
import { adb, enterPin, openTab, text } from './haydn';

export const PORT = 8790;

export const servePage = () => spawn('python3', ['-m', 'http.server', String(PORT), '--bind', '127.0.0.1', '--directory', join(__dirname, '../../../web')], { stdio: 'ignore' });

export const open = (folder: string) => chromium.launchPersistentContext(folder, {
  // Another Chromium than the one Playwright downloads for itself.
  executablePath: process.env.HAYDN_CHROMIUM || undefined,
  args: ['--host-resolver-rules=MAP 10.0.2.2 127.0.0.1'],
  viewport: { width: 1100, height: 760 },
  screen: { width: 1100, height: 760 },
});

export const until = (check: () => Promise<boolean>, timeout = 30_000) => expect.poll(check, { timeout }).toBe(true);

export async function openLinkedDevices(phone: Phone) {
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

export async function linkBrowser(alice: Phone, page: Page, name = 'Test browser') {
  await openLinkedDevices(alice);
  // A code from an earlier run stays valid for five minutes.
  if (await text(alice, 'Cancel').isVisible()) await text(alice, 'Cancel').tap();
  await text(alice, 'Link browser or device').tap();
  await enterPin(alice, () => text(alice, 'Copy link').isVisible());
  await text(alice, 'Copy link').tap();
  const link = await copiedLink(alice);

  await page.getByLabel('Link from your phone').fill(link);
  await page.getByLabel('Name shown on your phone').fill(name);
  await page.getByRole('button', { name: 'Link browser' }).click();
  await until(() => page.getByText('Now approve this browser').isVisible());
  const id = /ID is ([0-9a-f ]+)\./.exec(await page.locator('#linkStatus').innerText())![1];

  await openLinkedDevices(alice);
  await until(async () => {
    if (await text(alice, 'Check for request').isVisible()) await text(alice, 'Check for request').tap();
    return text(alice, name).isVisible();
  });
  await expect(text(alice, `ID · ${id}`)).toBeVisible();
  await text(alice, 'Approve').last().tap();
  await enterPin(alice, () => page.locator('#app').isVisible());
  await until(() => page.getByText('Connected to your phone').isVisible());
}
