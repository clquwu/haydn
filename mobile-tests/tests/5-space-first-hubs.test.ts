import { expect, test } from './support/phones';
import { fill, openTab, tapAdd, text } from './support/haydn';

// Needs Alice's account. With the signed list of servers, so only with `set.sh https`.
test.skip(!process.env.HAYDN_LOCAL_HTTPS, 'needs `set.sh https`');

test('a new Space on the usual server gets a backup hub by itself', async ({ phones: { alice } }) => {
  test.setTimeout(120_000);
  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), `Usual ${Date.now().toString(36).slice(-4)}`);
  await alice.screen.keyboard.hide();
  // The address stays as it is.
  await text(alice, 'Create Space').last().tap();
  await expect(text(alice, '2 hubs')).toBeVisible({ timeout: 45_000 });
});
