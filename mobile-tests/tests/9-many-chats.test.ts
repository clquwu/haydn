import { talks } from './support/calls';
import { expect, test, type Phone } from './support/phones';
import { adb, createAccount, fill, inviteLink, openTab, send, startOver, tapAdd, text } from './support/haydn';

test.describe.configure({ mode: 'serial' });

/*
 * The SDK opens at most 8 things in the whole app: accounts and chats. Somebody with 20 chats needs far more, one after the
 * other. Empties both phones. The 20 chats are all between Alice and Bob: for the app each one is a chat of its own, with its own
 * accounts and keys. HAYDN_CHATS: how many (20). HAYDN_ROUNDS: how often Alice goes through all of them (2).
 */
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const MANY = Number(process.env.HAYDN_CHATS ?? 20);
const ROUNDS = Number(process.env.HAYDN_ROUNDS ?? 2);
const MINUTE = 60_000;
const tag = Date.now().toString(36).slice(-4);
const said = (words: string, n: number) => new RegExp(`${words} ${n} ${tag}`);
const middle = (all: number[]) => all.slice().sort((a, b) => a - b)[Math.floor(all.length / 2)];

/** What the app wrote about the SDK so far. No IDs in these lines. */
const sdk = (phone: Phone) => adb(phone, 'logcat', '-d', '-s', 'HaydnSdk:*').split('\n').filter((line) => line.includes('HaydnSdk:')).map((line) => line.split('HaydnSdk: ')[1]);

/** Fails if the SDK refused something, or if there was no room for longer than a moment. */
function nothingRefused(phones: Record<string, Phone>, when: string) {
  for (const [name, phone] of Object.entries(phones)) {
    const lines = sdk(phone);
    const times = lines.flatMap((line) => /^Opened in (\d+) ms: account$/.exec(line)?.[1] ?? []).map(Number);
    const waited = lines.filter((line) => line.startsWith('No room for'));
    console.log(`SDK ${when}, ${name}: ${lines.filter((line) => line.startsWith('Opened')).length} opened, no room ${waited.length} times; accounts opened again: ${times.length}, half within ${middle(times)} ms, slowest ${Math.max(0, ...times)} ms`);
    expect(lines.filter((line) => /^(The SDK refused|Gave up waiting)/.test(line)), `${name}, ${when}`).toEqual([]);
  }
}

async function newChat(alice: Phone, bob: Phone, n: number) {
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^Send (private )?request$/)).toBeVisible({ timeout: MINUTE });
  await bob.screen.keyboard.hide();
  await text(bob, /^Send (private )?request$/).tap();
  await text(alice, 'Requests (1)').tap({ timeout: MINUTE });
  await text(alice, 'Accept').tap();
  await expect(text(alice, 'Only people in this chat can read messages')).toBeVisible({ timeout: MINUTE });
  await send(alice, `Chat ${n} ${tag}`);
  await openTab(bob, 'Chats');
  await expect(text(bob, said('Chat', n)).first()).toBeVisible({ timeout: MINUTE });
}

/** Opens the chat whose last message is [words], as its owner does: from the list, where the oldest one is at the bottom. */
async function openByLast(phone: Phone, words: RegExp) {
  await openTab(phone, 'Chats');
  const row = text(phone, words).first();
  await row.scrollIntoViewIfNeeded({ maxSwipes: 20 });
  await row.tap();
  await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible();
}

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(({ phones: { alice, bob } }) => { for (const phone of [alice, bob]) { adb(phone, 'logcat', '-G', '16M'); adb(phone, 'logcat', '-c'); } });

test(`${MANY} chats can be made one after the other`, async ({ phones: { alice, bob } }) => {
  test.setTimeout((5 + 2 * MANY) * MINUTE);
  await createAccount(alice, 'Alice');
  await createAccount(bob, 'Bob');
  const taken: number[] = [];
  for (let n = 1; n <= MANY; n++) {
    const began = Date.now();
    await newChat(alice, bob, n);
    taken.push(Date.now() - began);
  }
  console.log(`MADE ${MANY} chats: half within ${middle(taken)} ms, the last five ${taken.slice(-5).join(', ')} ms`);
  nothingRefused({ alice, bob }, 'after the new chats');
});

test('writing in all of them in turn works, and does not get slower', async ({ phones: { alice, bob } }) => {
  test.setTimeout((5 + ROUNDS * MANY) * MINUTE);
  await openTab(bob, 'Chats');
  const taken: number[][] = [];
  let before = 'Chat';
  for (let round = 1; round <= ROUNDS; round++) {
    const words = `Round${round}`;
    taken.push([]);
    for (let n = 1; n <= MANY; n++) {
      await openByLast(alice, said(before, n));
      const began = Date.now();
      await send(alice, `${words} ${n} ${tag}`);
      await expect(text(bob, said(words, n)).first()).toBeVisible({ timeout: MINUTE });
      taken.at(-1)!.push(Date.now() - began);
    }
    before = words;
    console.log(`SWITCH round ${round}: a message after changing the chat was there in half of them within ${middle(taken.at(-1)!)} ms, slowest ${Math.max(...taken.at(-1)!)} ms`);
  }
  nothingRefused({ alice, bob }, 'after the rounds');
  expect(Math.max(...taken.flat()), 'slower than 20 seconds').toBeLessThan(20_000);
});

test('a new chat, a first call and a voice channel work after that', async ({ phones: { alice, bob } }) => {
  test.setTimeout(8 * MINUTE);
  await newChat(alice, bob, MANY + 1);
  await openByLast(bob, said('Chat', MANY + 1));
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Audio call').tap();
  await bob.screen.getByLabel('Answer with audio').tap({ timeout: MINUTE });
  for (const phone of [alice, bob]) await talks(phone);
  await alice.screen.getByLabel('End call').tap();
  for (const phone of [alice, bob]) await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible();

  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), `Many ${tag}`);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap({ timeout: MINUTE });
  const id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await alice.screen.getByLabel('Close Invite people').tap();
  await bob.openUrl(`haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`);
  await text(bob, 'Join Space').last().tap();
  await expect(text(bob, '2 members')).toBeVisible({ timeout: MINUTE });
  for (const phone of [alice, bob]) {
    await openTab(phone, 'Spaces');
    await text(phone, 'town-hall').first().tap();
  }
  for (const phone of [alice, bob]) await expect(text(phone, /1 peer/)).toBeVisible({ timeout: MINUTE });
  // Messages still arrive meanwhile.
  await openByLast(alice, said(`Round${ROUNDS}`, 1));
  await send(alice, `In the room 1 ${tag}`);
  await openTab(bob, 'Chats');
  await expect(text(bob, said('In the room', 1)).first()).toBeVisible({ timeout: MINUTE });
  for (const phone of [bob, alice]) {
    await openTab(phone, 'Spaces');
    await phone.screen.getByLabel('Leave voice channel').tap();
  }
  nothingRefused({ alice, bob }, 'at the end');
});
