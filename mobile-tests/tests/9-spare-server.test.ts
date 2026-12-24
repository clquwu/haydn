import { APP, expect, test } from './support/phones';
import { adb, openTab, servers, text } from './support/haydn';

// Needs an account on Bob's phone, and an app and releases as in 9-update.test.ts, without linked browsers.
test.skip(!process.env.HAYDN_RELEASES, 'HAYDN_RELEASES is not set');
test.afterAll(() => servers('resume', 'relay'));

test('a phone whose servers are all gone finds the update on the spare one, once asked', async ({ phones: { bob } }) => {
  test.setTimeout(240_000);
  await openTab(bob, 'You');
  // What a normal build leaves out.
  for (let i = 0; i < 6; i++) { await expect(text(bob, /^Linked devices/)).not.toBeVisible(); await bob.screen.swipe('up'); }

  servers('pause', 'relay');
  try {
    adb(bob, 'shell', 'am', 'force-stop', APP);
    adb(bob, 'shell', 'run-as', APP, 'rm', '-rf', 'cache/update', 'shared_prefs/haydn_updates.xml');
    await bob.launchApp(APP);
    await openTab(bob, 'You');
    await text(bob, 'App updates').scrollIntoViewIfNeeded();
    await text(bob, 'App updates').tap();
    const spare = text(bob, 'Ask the spare server');
    await expect.poll(async () => {
      const check = text(bob, 'Check for updates');
      if (!(await spare.isVisible()) && await check.isVisible()) await check.tap();
      await new Promise((done) => setTimeout(done, 4_000));
      return spare.isVisible();
    }, { timeout: 120_000 }).toBe(true);
    // Nothing was asked there before.
    await expect(text(bob, /^Version .* is available$/)).not.toBeVisible();
    await spare.tap();
    await expect(text(bob, /^Version .* is available$/).first()).toBeVisible({ timeout: 60_000 });
  } finally {
    servers('resume', 'relay');
  }
});
