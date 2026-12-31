import { expect, test, type Phone } from './support/phones';
import { adb, createAccount, field, fill, inviteLink, openChat, openTab, startOver, text } from './support/haydn';
import { forgetLog, talk } from './support/quilibrium';

test.describe.configure({ mode: 'serial' });

/*
 * What each server hears of while a chat is set up. No server may be asked about the real account of the other person, or get
 * this phone's, or it could tell from the time whose chat it is. Empties both phones. The app's test build writes down which
 * kinds of accounts a request names: me, them, chat, their-chat. These phones must not have the file `records-soon`.
 */
const tag = Date.now().toString(36).slice(-4);
const OTHER = process.env.HAYDN_RELAY_URL?.startsWith('https:') ? 'https://10.0.2.2:8791' : 'http://10.0.2.2:8791';

const asked = (phone: Phone) =>
  adb(phone, 'logcat', '-d', '-s', 'HaydnWho:*').toString().split('\n').map((line) => line.split('HaydnWho: ')[1]?.trim()).filter((line): line is string => !!line);
const isReal = (who: string) => (line: string) => line.includes(`{${who}}`) || new RegExp(` (signed by|names)( [a-z+-]+\\+)? ?${who}(\\+|$)`).test(line);

/** What the real account does anyway, however many chats there are. Nothing here says that a chat begins. */
const USUAL = [
  /^ASK \/v1\/changes/,
  // The name for that question.
  /^GET \/v1\/changes\/name (at own server|signed by me)/,
  /^(GET|POST|PUT) \/v1\/(backup|vouchers|passing|handles)\b/,
  /^(GET|ASK) .*\/v1\/accounts\/\{me\}/,
];

function check(phone: Phone, name: string, alsoTheirs: RegExp[] = []) {
  const lines = asked(phone);
  console.log(`${name}:\n  ${[...new Set(lines)].sort().join('\n  ')}`);
  expect(lines.length).toBeGreaterThan(0);
  expect(lines.filter(isReal('them')).filter((line) => !alsoTheirs.some((usual) => usual.test(line))), `${name} asked about the other person`).toEqual([]);
  const own = lines.filter(isReal('me'));
  expect(own.filter((line) => line.includes('another server')), `${name} is known on a server of somebody else`).toEqual([]);
  expect(own.filter((line) => !USUAL.some((usual) => usual.test(line))), `${name} did something with the real account`).toEqual([]);
}

const later = (...phones: Phone[]) => phones.forEach((phone) => adb(phone, 'shell', 'run-as chat.haydn.app rm -f files/records-soon'));

async function firstMessages(alice: Phone, bob: Phone, what: string) {
  await openChat(bob, 'Alice');
  await talk(bob, alice, `First ${what} ${tag}`, 90_000);
  await talk(alice, bob, `Second ${what} ${tag}`, 60_000);
}

for (const [what, relays] of [['invite', undefined], ['invite of another server', OTHER]] as const) {
  test(`by ${what}, no server hears of a real account`, async ({ phones: { alice, bob } }) => {
    test.setTimeout(300_000);
    await startOver(alice, bob);
    later(alice, bob);
    await createAccount(alice, 'Alice');
    await alice.screen.getByLabel('New chat').tap();
    await text(alice, 'Create one-time invite').tap();
    await bob.openUrl(await inviteLink(alice));
    await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
    [alice, bob].forEach(forgetLog);
    await createAccount(bob, 'Bob', { hello: `Hi ${tag}` }, relays);
    await text(alice, 'Requests (1)').tap({ timeout: 60_000 });
    await text(alice, 'Accept').tap();
    await firstMessages(alice, bob, what);
    check(alice, 'Alice');
    // Making the account is part of this one.
    check(bob, 'Bob');
  });
}

test('by username, only the one who is asked is named', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await startOver(alice, bob);
  later(alice, bob);
  await createAccount(alice, 'Alice');
  await createAccount(bob, 'Bob');
  const name = `who_${tag}`;
  await openTab(alice, 'You');
  await text(alice, 'Username').first().tap();
  await fill(alice.screen.getByRole('textfield').last(), name);
  await alice.screen.keyboard.hide();
  await text(alice, /^Publish/).last().tap();
  await expect(text(alice, `Active: @${name}`).first()).toBeVisible({ timeout: 30_000 });
  [alice, bob].forEach(forgetLog);
  await bob.screen.getByLabel('New chat').tap();
  await text(bob, 'Join').first().tap();
  await fill(field(bob), `@${name}`);
  await bob.screen.keyboard.hide();
  await text(bob, `Send request to @${name}`).tap();
  await openTab(alice, 'Chats');
  await text(alice, '1 contact request').tap({ timeout: 60_000 });
  await text(alice, 'Accept').tap();
  await firstMessages(alice, bob, 'name');
  check(alice, 'Alice');
  // The username belongs to that account, so this can't be hidden, see PRIVACY.md.
  check(bob, 'Bob', [/^GET \/v1\/accounts\/\{them\}\/statements\/latest/]);
});
