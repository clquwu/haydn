import { expect, test } from './support/phones';
import { createAccount, field, fill, openChat, openTab, send, startOver, text } from './support/haydn';

test.describe.configure({ mode: 'serial' });
test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));

// Alice and Bob have no server in common.
const name = `bob_${Date.now().toString(36).slice(-6)}`;
const THEIRS = '10.0.2.2:8791';
// Over https the app adds the other server from the signed list, so they would have both in common. See 9-one-listed-server.
test.skip(!!process.env.HAYDN_LOCAL_HTTPS, 'needs servers that are on no list');

test('somebody on another server can be found by username', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await createAccount(alice, 'Alice', undefined, `http://10.0.2.2:8787`);
  await createAccount(bob, 'Bob', undefined, `http://${THEIRS}`);
  await openTab(bob, 'You');
  await text(bob, 'Username').first().tap();
  await fill(bob.screen.getByRole('textfield').last(), name);
  await bob.screen.keyboard.hide();
  await text(bob, /^Publish/).last().tap();
  await expect(text(bob, `People on other servers type @${name}@${THEIRS}`)).toBeVisible({ timeout: 30_000 });

  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Join').first().tap();
  await fill(field(alice), `@${name}@${THEIRS}`);
  await alice.screen.keyboard.hide();
  await text(alice, new RegExp(`^Send request to @${name}@`)).tap();
  await expect(text(alice, 'Use another server?')).toBeVisible();
  await expect(text(alice, `http://${THEIRS}`)).toBeVisible();
  await text(alice, 'Send request').tap();

  await openTab(bob, 'Chats');
  await text(bob, '1 contact request').tap({ timeout: 60_000 });
  await text(bob, 'Accept').tap();
  await openChat(alice, 'Bob');
  await send(alice, 'From my server to yours');
  await expect(text(bob, 'From my server to yours')).toBeVisible({ timeout: 45_000 });
  await send(bob, 'And back');
  await expect(text(alice, 'And back')).toBeVisible();
});
