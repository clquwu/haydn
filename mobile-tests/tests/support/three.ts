import { writeFileSync } from 'node:fs';
import { android } from 'mobilewright';
import { APP, expect, test as twoPhones, textsOn, type Phone } from './phones';
import { createAccount, openTab, inviteLink, servers, text } from './haydn';

// A third phone is needed: `export HAYDN_PHONE_C=haydn_c`, then `scripts/two-phones.sh third` and the tests in the same shell.
const third = process.env.HAYDN_PHONE_C;
export const test = twoPhones.extend<{ thirdShot: void }, { carol: Phone }>({
  // After `phones`, whose first connection starts the server all three share.
  carol: [async ({ phones: _ }, use) => {
    const carol = await android.launch({ deviceId: third!, bundleId: APP, animations: 'off', actionTimeout: 15_000, expectTimeout: 30_000 });
    try { await use(carol); } finally { await carol.close(); }
  }, { scope: 'worker', timeout: 120_000 }],
  thirdShot: [async ({ carol }, use, testInfo) => {
    await use();
    if (testInfo.status !== testInfo.expectedStatus) writeFileSync(testInfo.outputPath('carol.txt'), textsOn(carol));
  }, { auto: true }],
});

/** Makes the tests of a file run in order, on three phones with new installs. */
export function startOver() {
  test.describe.configure({ mode: 'serial' });
  test.skip(!third, 'needs a third phone');
  // Empties the app, and opens it again. The tests of another file may have used the same connection.
  test.beforeAll(async ({ phones: { alice, bob }, carol }) => {
    servers('apps');
    for (const phone of [alice, bob, carol]) await phone.launchApp(APP);
  });
}

/** Invites `guest`, who still has to set up an account, into a chat with `alice`. */
export async function befriend(alice: Phone, guest: Phone, name: string) {
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await expect(text(alice, 'Copy link')).toBeVisible();
  await guest.openUrl(await inviteLink(alice));
  // On an emulator that has just started, the first field is selected and the keyboard covers the button.
  await guest.screen.keyboard.hide();
  // The third phone may just have been started.
  await expect(text(guest, /^(Chat with |You’re invited)/)).toBeVisible({ timeout: 60_000 });
  await createAccount(guest, name, { hello: `Hi, it is ${name}` });
  await text(alice, 'Requests (1)').tap({ timeout: 45_000 });
  await text(alice, 'Accept').tap();
  await expect(text(alice, 'Only people in this chat can read messages')).toBeVisible();
}
