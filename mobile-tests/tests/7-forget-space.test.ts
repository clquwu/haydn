import { expect, test } from './support/phones';
import { openTab, servers, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';

// Needs the chat from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts. It replaces Bob's phone.
const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
test.skip(!!process.env.HAYDN_HUB_URL && !process.env.HAYDN_LOCAL_HTTPS, 'Only the local servers can be paused.');
test.afterAll(() => servers('resume', 'space'));

test('a Space from a backup whose server is gone can be removed, and stays away', async ({ phones: { bob } }) => {
  test.setTimeout(420_000);
  // The list of Spaces is saved up to 50 s after a change.
  await wait(75);
  const words = await readWords(bob);
  emptyPhone(bob);
  servers('pause', 'space');
  await restoreFrom(bob, 'Bob', words, RELAY);
  await openTab(bob, 'Spaces');
  const waiting = text(bob, /^Space on /);
  await text(bob, 'Add').or(text(bob, /^Spaces from your backup/)).first().tap({ timeout: 60_000 });
  await expect(waiting.first()).toBeVisible({ timeout: 60_000 });
  for (let left = await waiting.count(); left > 0; left--) {
    await waiting.first().tap();
    const remove = text(bob, 'Remove from this phone');
    for (let i = 0; i < 5 && !(await remove.first().isVisible()); i++) await bob.screen.swipe('up');
    await remove.first().tap();
    await expect(text(bob, 'Cancel')).toBeVisible();
    await remove.last().tap();
    await expect(waiting).toHaveCount(left - 1, { timeout: 30_000 });
  }
  servers('resume', 'space');
  await wait(45);
  await openTab(bob, 'Spaces');
  await expect(text(bob, 'Welcome to Spaces')).toBeVisible();
  await expect(text(bob, /^Spaces from your backup/)).not.toBeVisible();
});
