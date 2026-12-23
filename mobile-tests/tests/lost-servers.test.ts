import { expect, test } from './support/phones';
import { fill, openTab, servers, text } from './support/haydn';
import { address, localServers } from './support/local-servers';

// Needs Alice from 7-account.test.ts, whose account has had more than one phone: a new server only takes an account with its
// whole history, and here the only server that had it is gone. Her chats don't come along, so nothing that needs them can follow.
const NEW = 8797;
const { start, allow, ask, cutOff, stopAll } = localServers('new');

test.afterAll(async ({ phones: { alice } }) => {
  servers('resume', 'relay');
  cutOff(alice, NEW);
  await stopAll();
});

test('an account moves to a new server after its only one is gone', async ({ phones: { alice } }) => {
  test.setTimeout(240_000);
  // The app saves the history while it still has a server.
  await openTab(alice, 'Chats');
  await new Promise((done) => setTimeout(done, 40_000));
  servers('pause', 'relay');
  await start(NEW, NEW);
  allow(alice, NEW);

  await openTab(alice, 'You');
  await text(alice, 'Server addresses').scrollIntoViewIfNeeded();
  await text(alice, 'Server addresses').first().tap();
  await fill(alice.screen.getByRole('textfield').last(), address(NEW));
  await alice.screen.keyboard.hide();
  await text(alice, 'Save servers').scrollIntoViewIfNeeded();
  await expect.poll(async () => {
    if (await text(alice, 'Save servers').isVisible()) await text(alice, 'Save servers').tap();
    return expect(text(alice, 'Saved')).toBeVisible({ timeout: 20_000 }).then(() => true, () => false);
  }, { timeout: 120_000 }).toBe(true);
  // From the first record on, without a gap.
  expect(ask(NEW, 'SELECT MIN(revision) || " " || (COUNT(*) > 1) || " " || (MAX(revision) = COUNT(*)) FROM account_statements')).toBe('1 1 1');
});
