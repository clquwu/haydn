import { APP, expect, test, type Phone } from './support/phones';
import { adb, enterPin, field, fill, openTab, setupStep, skipLockStep, text, useServers } from './support/haydn';
import { emptyPhone } from './support/restore';

// Needs the chat from 1-chat.test.ts. Bob's words must not be marked as saved yet, or the file asks for them. It replaces Bob's phone.
const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const password = 'correct horse battery';

async function scrollTo(phone: Phone, label: string | RegExp) {
  const row = text(phone, label).first();
  for (let i = 0; i < 6 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  return row;
}

test('an account can be moved with a backup file, and its messages come back', async ({ phones: { bob } }) => {
  test.setTimeout(240_000);
  const backups = () => adb(bob, 'shell', 'ls /sdcard/Download').split('\n').map((name) => name.trim()).filter((name) => name.startsWith('haydn-account'));
  const before = backups();
  await openTab(bob, 'You');

  await (await scrollTo(bob, 'Back up messages now')).tap();
  await expect(text(bob, /^Backed up \d+ new message|^Message backup is up to date/)).toBeVisible({ timeout: 40_000 });

  await bob.screen.swipe('down');
  await (await scrollTo(bob, 'Encrypted key backup')).tap();
  await scrollTo(bob, 'Export .haydn-backup');
  const fields = bob.screen.getByRole('textfield');
  await fill(fields.nth((await fields.count()) - 2), password);
  await bob.screen.keyboard.hide();
  await fill(fields.last(), password);
  await bob.screen.keyboard.hide();
  await (await scrollTo(bob, 'Export .haydn-backup')).tap();
  await enterPin(bob, () => text(bob, /^save$/i).isVisible());
  await text(bob, /^save$/i).tap();
  await expect.poll(() => backups().length).toBe(before.length + 1);
  const name = backups().find((each) => !before.includes(each))!;
  const file = `'/sdcard/Download/${name}'`;
  // The name shows up before the contents.
  await expect.poll(() => Number(adb(bob, 'shell', `cat ${file} | wc -c`))).toBeGreaterThan(200);
  // The file holds nothing readable.
  expect(adb(bob, 'shell', `cat ${file}`)).not.toMatch(/Bob|Alice/);

  emptyPhone(bob);
  await bob.launchApp(APP);
  await useServers(bob, RELAY);
  await setupStep(bob, 'I already have an account', 'Welcome back');
  // Typed words stay for a look into another app, but not for whoever finds the phone later.
  const words = 'abandon ability able';
  await scrollTo(bob, /^24 recovery words/);
  await fill(bob.screen.getByRole('textfield').last(), words);
  await bob.screen.keyboard.hide();
  for (const turned of ['1', '0']) {
    adb(bob, 'shell', 'settings', 'put', 'system', 'accelerometer_rotation', '0');
    adb(bob, 'shell', 'settings', 'put', 'system', 'user_rotation', turned);
    await new Promise((done) => setTimeout(done, 1_500));
    if (turned === '1') continue;
    await scrollTo(bob, words);
    await expect(text(bob, words)).toBeVisible();
  }
  for (const [away, stays] of [[3_000, true], [32_000, false]] as const) {
    await bob.screen.pressButton('HOME');
    await new Promise((done) => setTimeout(done, away));
    await bob.launchApp(APP);
    await expect(text(bob, /^24 recovery words/)).toBeVisible();
    expect(await text(bob, words).isVisible()).toBe(stays);
  }
  await bob.screen.swipe('down');
  await (await scrollTo(bob, 'Import .haydn-backup file')).tap();
  await text(bob, name).last().tap();
  await expect(text(bob, 'Unlock backup')).toBeVisible();

  await fill(bob.screen.getByRole('textfield').last(), 'wrong password 123');
  await bob.screen.keyboard.hide();
  await text(bob, 'Unlock backup').tap();
  await expect(text(bob, /^Couldn’t unlock the backup/)).toBeVisible({ timeout: 40_000 });
  await fill(bob.screen.getByRole('textfield').last(), password);
  await bob.screen.keyboard.hide();
  await text(bob, 'Unlock backup').tap();
  await expect(text(bob, 'Backup unlocked.')).toBeVisible({ timeout: 40_000 });
  adb(bob, 'shell', `rm ${file}`);

  await setupStep(bob, 'Continue', 'Almost there');
  await expect.poll(() => field(bob, 0).getText()).toContain('Bob');
  await (await scrollTo(bob, 'Restore Haydn account')).tap();
  await skipLockStep(bob);
  await text(bob, 'Alice').last().tap();
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
  await expect(text(bob, /Archived · Read only/)).not.toBeVisible();
  // The other tests have added a lot below it since.
  const first = text(bob, 'Got all eight').first();
  for (let i = 0; i < 25 && !(await first.isVisible()); i++) await bob.screen.swipe('down');
  await expect(first).toBeVisible();
});
