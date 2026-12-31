import { APP, expect, test } from './support/phones';
import { adb, inviteLink, openTab, text } from './support/haydn';

// Run by hand after older-app: Bob still has the older version, Alice this one.
test('an invite of this version says on an older one that it needs an update, and asks nobody', async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) await phone.launchApp(APP);
  await openTab(alice, 'Chats');
  await openTab(bob, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await expect(text(alice, 'Copy link')).toBeVisible();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /newer version|update/i).first()).toBeVisible({ timeout: 20_000 });
  // It still shows the form, but nothing leaves the phone.
  await text(bob, /^Send (private )?request$/).scrollIntoViewIfNeeded();
  await text(bob, /^Send (private )?request$/).tap();
  await expect(text(bob, /newer version/i).first()).toBeVisible();
  await new Promise((done) => setTimeout(done, 10_000));
  await expect(text(alice, /^Requests \(/)).toHaveCount(0);
  for (const phone of [alice, bob]) adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
});
