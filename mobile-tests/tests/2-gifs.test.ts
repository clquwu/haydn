import { expect, test } from './support/phones';
import { fill, openChat, openTab, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts. The local relay serves its own small set of GIFs.
test('a GIF can be searched, kept as a favorite and sent', async ({ phones: { alice, bob } }) => {
  await openTab(alice, 'Chats');
  await openTab(bob, 'Chats');
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  const { screen } = alice;
  await screen.keyboard.hide();
  await screen.getByLabel('GIFs').tap();
  await text(alice, 'Trending').first().tap();
  await expect(screen.getByLabel('Favorite GIF').nth(1)).toBeVisible();

  await fill(screen.getByRole('textfield').last(), 'party');
  // Until the search ends, the GIFs from before stay, and one of those would become the favorite.
  await new Promise((done) => setTimeout(done, 600));
  await expect(screen.getByLabel('Loading GIFs')).toBeHidden({ timeout: 20_000 });
  await expect(screen.getByLabel('party', { exact: false }).first()).toBeVisible();
  await screen.keyboard.hide();
  if (!(await screen.getByLabel('Remove favorite').first().isVisible())) await screen.getByLabel('Favorite GIF').first().tap();
  await expect(screen.getByLabel('Remove favorite').first()).toBeVisible();
  await screen.getByLabel('Clear search').tap();
  await text(alice, 'Favorites').tap();
  await expect(screen.getByLabel('Remove favorite')).toHaveCount(1);
  await screen.getByLabel('party', { exact: false }).first().tap();
  await expect(screen.getByLabel('Attach photo or file')).toBeVisible();
  await expect(bob.screen.getByLabel('Animated GIF').last()).toBeVisible();
});
