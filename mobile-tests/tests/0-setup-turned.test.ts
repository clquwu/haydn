import { APP, expect, test, type Phone } from './support/phones';
import { adb, createAccount, field, fill, inviteLink, openTab, send, setupStep, startOver, text } from './support/haydn';

// Empties the app on both phones and leaves a chat between Alice and Bob.
const turn = async (phone: Phone, sideways: boolean) => {
  adb(phone, 'shell', 'settings put system accelerometer_rotation 0');
  adb(phone, 'shell', `settings put system user_rotation ${sideways ? 1 : 0}`);
  await new Promise((done) => setTimeout(done, 1_500));
};

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.afterAll(async ({ phones: { bob } }) => { await turn(bob, false); });

test('turning the phone during setup makes one account and sends one request', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await createAccount(alice, 'Alice');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  // What was typed is still there after turning.
  await setupStep(bob, 'Create account', 'What’s your name?');
  await fill(field(bob, 0), 'Turning Bob');
  await bob.screen.keyboard.hide();
  await turn(bob, true);
  await turn(bob, false);
  await expect.poll(() => field(bob, 0).getText()).toContain('Turning Bob');
  await bob.screen.getByLabel('Back').tap();

  const made = createAccount(bob, 'Bob', { hello: 'Hello while turning' });
  // Its last step waits for the new account, which takes a few seconds.
  const turning = (async () => {
    await expect(text(bob, 'Setting up your account…')).toBeVisible({ timeout: 90_000 }).catch(() => {});
    await turn(bob, true);
    await turn(bob, false);
  })();
  await Promise.all([made, turning]);
  await text(alice, 'Requests (1)').tap({ timeout: 60_000 });
  await expect(text(alice, 'Hello while turning')).toHaveCount(1);
  await text(alice, 'Accept').tap();
  await expect(text(alice, 'Only people in this chat can read messages')).toBeVisible();
  await send(alice, 'Only one Bob');
  await openTab(bob, 'Chats');
  await text(bob, 'Alice').first().tap();
  await expect(text(bob, 'Only one Bob')).toBeVisible();
  adb(bob, 'shell', 'am', 'force-stop', APP);
  await bob.launchApp(APP);
  await openTab(bob, 'Chats');
  await expect(text(bob, 'Alice')).toHaveCount(1);
});
