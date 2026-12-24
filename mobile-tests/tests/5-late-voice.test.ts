import { expect, test, type Phone } from './support/phones';
import { openTab, text } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, and `turnserver`. Takes twelve minutes.
test('somebody who joins a voice channel after ten minutes is connected', async ({ phones: { alice, bob } }) => {
  test.setTimeout(900_000);
  const join = async (phone: Phone) => {
    await openTab(phone, 'Spaces');
    const channels = phone.screen.getByLabel('Show channels or swipe right');
    if (await channels.isVisible()) await channels.tap();
    await text(phone, 'town-hall').first().tap();
    await expect(text(phone, 'Voice connected')).toBeVisible();
  };
  await join(alice);
  // What a server gives for the way through it runs out after ten minutes.
  for (let i = 0; i < 22; i++) {
    await new Promise((done) => setTimeout(done, 30_000));
    await expect(text(alice, 'Voice connected')).toBeVisible();
  }
  await join(bob);
  for (const phone of [alice, bob]) await expect(text(phone, /1 peer/)).toBeVisible({ timeout: 45_000 });
  await new Promise((done) => setTimeout(done, 15_000));
  for (const phone of [alice, bob]) await expect(text(phone, /1 peer/)).toBeVisible();
  for (const phone of [alice, bob]) await phone.screen.getByLabel('Leave voice channel').tap();
});
