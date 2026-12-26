import { APP, expect, test } from './support/phones';
import { adb, createAccount, inviteLink, openChat, openTab, send, startOver, text } from './support/haydn';

// Starts over with new accounts, and breaks Bob's. Only works with a debug version of the app.
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));

test('somebody whose account can’t be opened and who has no words can start over', async ({ phones: { alice, bob } }) => {
  test.setTimeout(400_000);
  const open = async () => { adb(bob, 'shell', `am force-stop ${APP}; am start -n ${APP}/.MainActivity`); await wait(4); };
  const meet = async (hello: string) => {
    await openTab(alice, 'Chats');
    await alice.screen.getByLabel('New chat').tap();
    await text(alice, 'Create one-time invite').tap();
    await bob.openUrl(await inviteLink(alice));
    await bob.screen.keyboard.hide();
    await createAccount(bob, 'Bob', { hello });
    await text(alice, /^(Requests \(1\)|1 contact request)$/).first().tap({ timeout: 60_000 });
    await text(alice, 'Accept').tap();
    await openChat(bob, 'Alice');
  };
  await createAccount(alice, 'Alice');
  await meet('The first one');
  await send(bob, 'From the old account');
  await expect(text(alice, 'From the old account')).toBeVisible();

  adb(bob, 'shell', `am force-stop ${APP}`);
  const broken = adb(bob, 'shell', `run-as ${APP} sh -c 'for f in $(find . -name "state.g*.enc"); do echo broken > $f; echo $f; done'`);
  expect(broken).toContain('.enc');
  await open();
  await expect(text(bob, /^Couldn’t open your saved account/)).toBeVisible();
  await expect(text(bob, 'Create account')).not.toBeVisible();
  await text(bob, 'Start over').tap();
  await text(bob, 'Cancel').tap();
  // Nothing happened yet, also after a restart.
  await open();
  await expect(text(bob, /^Couldn’t open your saved account/)).toBeVisible();
  await text(bob, 'Start over').tap();
  await expect(text(bob, 'Start over with a new account?')).toBeVisible();
  await text(bob, 'Erase and start over').tap();
  await expect(text(bob, 'Create account')).toBeVisible();
  await expect(text(bob, 'Start over')).not.toBeVisible();
  await expect(text(bob, /^Couldn’t open your saved account/)).not.toBeVisible();

  await meet('The second one');
  await expect(text(bob, 'From the old account')).not.toBeVisible();
  await send(bob, 'From the new account');
  await expect(text(alice, 'From the new account')).toBeVisible();
  await open();
  await openChat(bob, 'Alice');
  await expect(text(bob, 'From the new account')).toBeVisible();
});
