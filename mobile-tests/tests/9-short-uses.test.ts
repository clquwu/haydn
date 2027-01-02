import { writeFileSync } from 'node:fs';
import { APP, expect, test, type Phone } from './support/phones';
import { RELAY, adb, createAccount, field, fill, lock, openChat, openTab, send, startOver, text, unlock } from './support/haydn';
import { forgetLog, talk, wait } from './support/quilibrium';
import { backUp, emptyPhone, readWords, restoreFrom } from './support/restore';
import { befriend } from './support/three';

/*
 * Somebody who only uses their phone for 15 seconds at a time still sees who asks for a chat by username. The question about that is
 * signed during a use for a time up to 45 minutes later, and sent while the phone is locked. So this shows that a server takes such
 * a signature. No use of the phone shows in the signatures once there is a chat. The contact list and the message backup are saved in the same way, also with nothing new, and a restore gets both back.
 * Takes up to 75 minutes, and empties both phones. An emulator doesn't sleep as deeply as a phone.
 */
const name = `short_${Date.now().toString(36).slice(-5)}`;
const MINUTE = 60_000;
type Line = { at: number; said: string };

const asked = (phone: Phone): Line[] =>
  adb(phone, 'logcat', '-d', '-v', 'epoch', '-s', 'HaydnWho:*').toString().split('\n').flatMap((line) => {
    const found = /^\s*(\d+\.\d+).*HaydnWho: (.*)$/.exec(line.trim());
    return found ? [{ at: Number(found[1]) * 1_000, said: found[2].trim() }] : [];
  });
const now = (phone: Phone) => Number(adb(phone, 'shell', 'date +%s%3N').toString().trim());
const requests = (line: Line, by: string) => line.said.startsWith('GET /v1/handles/inbox/') && line.said.endsWith(` signed ${by}`);

const said: string[] = [];
const note = (line: string) => { said.push(line); console.log(line); writeFileSync(`${process.env.HAYDN_OUT ?? '/tmp/haydn'}-short.txt`, said.join('\n') + '\n'); };

test.describe.configure({ mode: 'serial' });

test('a request by username is seen in the next short use, and no use of the phone shows in the signatures', async ({ phones: { alice, bob } }) => {
  test.setTimeout(75 * MINUTE);
  await startOver(alice, bob);
  await createAccount(bob, 'Bob');
  await befriend(bob, alice, 'Carol');
  emptyPhone(alice);
  await alice.launchApp(APP);
  await createAccount(alice, 'Alice');
  adb(bob, 'logcat', '-G', '16M');
  await openTab(bob, 'You');
  await text(bob, 'Username').first().tap();
  await fill(bob.screen.getByRole('textfield').last(), name);
  await bob.screen.keyboard.hide();
  forgetLog(bob);
  await text(bob, /^Publish/).last().tap();
  await expect(text(bob, `Active: @${name}`).first()).toBeVisible({ timeout: 30_000 });
  // With the file from `startOver`, the next look is due right after this one, instead of 1 to 3 hours later.
  await expect.poll(() => asked(bob).some((line) => requests(line, 'by me')), { timeout: 6 * MINUTE }).toBe(true);
  await wait(10);
  await openTab(bob, 'Chats');
  adb(bob, 'shell', 'run-as chat.haydn.app rm -f files/records-soon');
  lock(bob);
  const lockedAt = now(bob);

  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Join').first().tap();
  await fill(field(alice), `@${name}`);
  await alice.screen.keyboard.hide();
  await text(alice, new RegExp(`^Send request to @${name}`)).tap();
  // Long enough for the next unlock to be a use of its own.
  await wait(4 * 60);

  const usedAt = now(bob);
  await unlock(bob);
  await wait(15);
  lock(bob);
  const endedAt = now(bob);
  const early = asked(bob).filter((line) => line.at > lockedAt && requests(line, 'by me'));
  expect(early, 'the own clock asked during the short use').toEqual([]);
  await expect.poll(() => asked(bob).some((line) => requests(line, 'ahead by me') && line.at > lockedAt), { timeout: 48 * MINUTE, intervals: [20_000] }).toBe(true);
  const ahead = asked(bob).filter((line) => requests(line, 'ahead by me') && line.at > lockedAt);
  note(`asked ${ahead.map((line) => `${((line.at - endedAt) / MINUTE).toFixed(1)} minutes`).join(', ')} after a use of ${((endedAt - usedAt) / 1_000).toFixed(0)} s`);
  expect(ahead[0].at - usedAt).toBeGreaterThan(3 * MINUTE);
  await wait(20);

  await unlock(bob);
  const seenFrom = Date.now();
  // Before the account's own clock could ask, which waits for at least a minute.
  await expect(text(bob, '1 contact request')).toBeVisible({ timeout: 20_000 });
  note(`shown ${((Date.now() - seenFrom) / 1_000).toFixed(1)} s after the unlock`);
  const signed = asked(bob).filter((line) => line.at > lockedAt && line.said.endsWith('signed by me'));
  note(`signed otherwise: ${signed.map((line) => line.said).join(', ') || 'nothing'}`);
  expect(signed).toEqual([]);

  await text(bob, '1 contact request').tap();
  await text(bob, 'Accept').tap();
  await openChat(alice, 'Bob');
  await talk(alice, bob, 'After a short use', 90_000).catch(async () => { await openChat(bob, 'Alice'); await talk(alice, bob, 'After a short use, again', 90_000); });
});

test('short uses alone save the contact list and the message backup', async ({ phones: { alice, bob } }) => {
  test.setTimeout(30 * MINUTE);
  const words = await readWords(bob);
  await backUp(bob);
  await openChat(bob, 'Alice');
  await talk(alice, bob, 'Only saved in short uses', 90_000);
  // Without the first file both are saved every 4 to 8 hours. The second moves the next time to 30 seconds after the use that finds it.
  // Restart after clearing records-soon so no 4-8 hour in-memory save blocks mayReplace from picking up saves-due.
  adb(bob, 'shell', 'run-as chat.haydn.app rm -f files/records-soon');
  await bob.terminateApp(APP);
  adb(bob, 'shell', 'run-as chat.haydn.app touch files/saves-due');
  await bob.launchApp(APP);
  await wait(50);
  lock(bob);
  const lockedAt = now(bob);
  const since = () => asked(bob).filter((line) => line.at > lockedAt);
  const ahead = () => since().filter((line) => line.said.endsWith(' signed ahead by me'));
  await wait(4 * 60);
  /** One short use, and what goes out after it. */
  const save = async () => {
    const before = ahead().length;
    adb(bob, 'shell', 'run-as chat.haydn.app touch files/saves-due');
    await unlock(bob);
    await wait(15);
    lock(bob);
    await wait(75);
    return ahead().slice(before).map((line) => line.said);
  };
  const count = (sent: string[], what: string) => sent.filter((said) => said.startsWith(what)).length;
  const isWhole = (sent: string[]) => count(sent, 'PUT /v1/backup/chunks/') > 0 && count(sent, 'PUT /v1/backup/slots/') > 1;
  let uses = 0;
  let sent: string[] = [];
  while (!isWhole(sent) && uses++ < 5) sent = await save();
  note(`saved after ${uses} uses:\n  ${sent.join('\n  ')}`);
  expect(isWhole(sent), 'the contact list, a part of the backup, and its list').toBe(true);

  // A server must not see whether something was new. The names of the parts are random.
  const looks = (lines: string[]) => lines.map((said) => said.replace(/chunks\/[0-9a-f]+/, 'chunks/…')).sort();
  const nothing = await save();
  await send(alice, 'Something new');
  // The first use may sign before the message is there, but not the second.
  await save();
  const again = await save();
  note(`with nothing new:\n  ${looks(nothing).join('\n  ')}\nthen:\n  ${looks(again).join('\n  ')}`);
  expect(isWhole(nothing)).toBe(true);
  expect(looks(again)).toEqual(looks(nothing));
  const signed = since().filter((line) => line.said.endsWith('signed by me')).map((line) => line.said);
  note(`signed otherwise: ${signed.join(', ') || 'nothing'}`);
  expect(signed).toEqual([]);

  await unlock(bob);
  emptyPhone(bob);
  await restoreFrom(bob, 'Bob', words, RELAY);
  await openChat(bob, 'Alice');
  await expect(text(bob, 'Only saved in short uses').last()).toBeVisible({ timeout: 90_000 });
  await expect(text(bob, 'Something new').last()).toBeVisible({ timeout: 90_000 });
});
