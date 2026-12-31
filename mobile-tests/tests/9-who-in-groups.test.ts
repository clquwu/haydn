import { talks } from './support/calls';
import { expect, test, type Phone } from './support/phones';
import { adb, createAccount, fill, inviteLink, openChat, openTab, pushFixture, send, sendNewestPhoto, startOver, text } from './support/haydn';
import { forgetLog, talk, wait } from './support/quilibrium';

test.describe.configure({ mode: 'serial' });

/*
 * Files and calls in a group go under accounts that are only for that group, never under that of a private chat or the real
 * one. The app's test build writes down who signs what, see 9-who-is-asked.test.ts. Empties both phones.
 */
const tag = Date.now().toString(36).slice(-4);
const group = `Trip ${tag}`;

type Line = { at: number; what: string };
const signed = (phone: Phone): Line[] => adb(phone, 'logcat', '-d', '-v', 'epoch', '-s', 'HaydnWho:*').toString().split('\n')
  .filter((line) => line.includes(' signed by ')).map((line) => ({ at: Number(line.trim().split(/\s+/)[0]), what: line.split('HaydnWho: ')[1].trim() }));
const by = (lines: Line[], path: RegExp) => [...new Set(lines.filter((line) => path.test(line.what)).map((line) => line.what.split(' signed by ')[1]))];

/** What the real account may still do close to a chat, and why. */
const MAY_BE_CLOSE = [
  /\/v1\/changes\/name/, // Once after each start of the app or of a server.
  /\/v1\/handles\//, // The same, for requests by username.
  /\/v1\/vouchers/, // At a random time. Only if none are left, right before a file that somebody waits for.
  /\/v1\/backup\//, // The contact list after a new chat or group, see PRIVACY.md.
];
const NEAR_S = 10;

function near(phone: Phone, name: string) {
  const lines = signed(phone);
  const real = lines.filter((line) => line.what.endsWith('signed by me'));
  const close = real.filter((one) => lines.some((other) => !other.what.endsWith('signed by me') && Math.abs(other.at - one.at) < NEAR_S));
  console.log(`${name}, real account within ${NEAR_S} s of one of a chat or group:\n  ${[...new Set(close.map((line) => line.what))].sort().join('\n  ')}`);
  expect(close.filter((line) => !MAY_BE_CLOSE.some((may) => may.test(line.what))).map((line) => line.what)).toEqual([]);
}

test('a group begins', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await startOver(alice, bob);
  await createAccount(alice, 'Alice');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: `Hi ${tag}` });
  await text(alice, 'Requests (1)').tap({ timeout: 60_000 });
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await talk(bob, alice, `First ${tag}`, 90_000);
  for (const phone of [alice, bob]) await openTab(phone, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), group);
  await alice.screen.keyboard.hide();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Create group').last().tap();
  await text(bob, group).first().tap({ timeout: 90_000 });
  await send(alice, 'Hello group');
  await expect(text(bob, 'Hello group')).toBeVisible({ timeout: 60_000 });
});

test('photos in a group go under an account of the group', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  // What follows the setting up is not what this looks at.
  await wait(30);
  for (const phone of [alice, bob]) {
    forgetLog(phone);
    pushFixture(phone, 'photo.png', `/sdcard/Pictures/haydn-who-${tag}.png`);
    await phone.screen.getByLabel('Attach photo or file').tap();
    await text(phone, 'Photo').first().tap();
    await sendNewestPhoto(phone, `haydn-who-${tag}.png`);
    await expect.poll(() => by(signed(phone), /^PUT \/v1\/blobs/), { timeout: 60_000 }).toEqual(['group']);
    await wait(NEAR_S);
    near(phone, 'After a photo');
  }
});

test('a call in a group goes under an account of the group', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  [alice, bob].forEach(forgetLog);
  await alice.screen.getByLabel('Audio call').tap();
  await bob.screen.getByLabel('Answer with audio').tap();
  await talks(alice);
  await alice.screen.getByLabel('End call').tap();
  if (await bob.screen.getByLabel('End call').isVisible()) await bob.screen.getByLabel('End call').tap({ timeout: 2_000 }).catch(() => {});
  for (const phone of [alice, bob]) {
    expect(by(signed(phone), /^GET \/v1\/turn\/credentials/)).toEqual(['group']);
    near(phone, 'After a call');
  }
});
