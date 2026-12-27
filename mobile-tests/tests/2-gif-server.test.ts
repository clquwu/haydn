import { execFileSync } from 'node:child_process';
import { type Phone, expect, serial, test } from './support/phones';
import { fill, openChat, openTab, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts, on servers that have a GIF server of their own (GIF_SERVER).
const servers = (process.env.HAYDN_RELAY_URL ?? '').split(',').map((server) => server.trim());

test('GIFs from our own server can be found, kept as a favorite and sent', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const found = servers[0].startsWith('https://') ? await (await fetch(`${servers[0]}/v1/gifs/search?q=happy%20dance&limit=20`)).json() : {};
  test.skip(found.provider !== 'server', 'no GIF server');
  await openTab(alice, 'Chats');
  await openTab(bob, 'Chats');
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  const { screen } = alice;
  await screen.keyboard.hide();
  await screen.getByLabel('GIFs').tap();
  await text(alice, 'Trending').first().tap();
  await expect(screen.getByLabel('Favorite GIF').nth(1)).toBeVisible({ timeout: 20_000 });

  await fill(screen.getByRole('textfield').last(), 'happy dance');
  await new Promise((done) => setTimeout(done, 600));
  await expect(screen.getByLabel('Loading GIFs')).toBeHidden({ timeout: 20_000 });
  await screen.keyboard.hide();
  await expect(screen.getByLabel('Retry GIF')).toHaveCount(0);
  await screen.getByLabel('Favorite GIF').first().tap();
  await expect(screen.getByLabel('Remove favorite').first()).toBeVisible();
  await screen.getByLabel('Clear search').tap();
  await text(alice, 'Favorites').tap();
  await expect(screen.getByLabel('Remove favorite')).toHaveCount(1);
  await screen.getByLabel(found.items[0].title).first().tap();

  await expect(screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 30_000 });
  for (const phone of [alice, bob]) {
    const gif = phone.screen.getByLabel('Animated GIF').last();
    await expect(gif).toBeVisible({ timeout: 30_000 });
    await expect.poll(() => moves(phone), { timeout: 30_000 }).toBe(true);
  }
});

/** Two pictures of the screen that aren't the same. The clock is on both, but a second is shorter than its minute. */
async function moves(phone: Phone): Promise<boolean> {
  const look = () => execFileSync('adb', ['-s', serial(phone), 'exec-out', 'screencap'], { maxBuffer: 64 * 1024 * 1024 });
  const first = look();
  const second = look();
  // Without the status bar.
  const top = Math.floor(first.length / 10);
  return !first.subarray(top).equals(second.subarray(top));
}
