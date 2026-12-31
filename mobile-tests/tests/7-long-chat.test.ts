import { APP, expect, test, type Phone } from './support/phones';
import { adb, createAccount, fill, inviteLink, lock, openActions, openChat, openTab, send, startOver, tapAction, text, unlock } from './support/haydn';
import { backUp, emptyPhone, readWords, restoreFrom } from './support/restore';

// Starts over with two new accounts. More messages than Haydn keeps in one piece, so older ones are stored in pages. Takes about 20 minutes.
const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const MANY = 800;
const tag = Date.now().toString(36).slice(-4);
const line = (i: number) => (i === 1 ? `Very first ${tag}` : `Line ${i} ${tag}`);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
let words = '';

test.describe.configure({ mode: 'serial' });
test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));

/** Scrolls back to the first message, loading what is asked for on the way, and returns the numbers of the lines it saw. */
async function readBack(phone: Phone) {
  const seen = new Set<number>();
  for (let i = 0; i < 400; i++) {
    for (const [, n] of JSON.stringify(await phone.screen.viewTree()).matchAll(new RegExp(`Line (\\d+) ${tag}`, 'g'))) seen.add(Number(n));
    if (await text(phone, line(1)).isVisible()) return seen;
    // Older ones load by themselves.
    await phone.screen.swipe('down');
  }
  throw new Error(`The first message was not found, only ${seen.size} others, the oldest is ${Math.min(...seen)}`);
}

/** Opens the chat at this message. */
async function jumpTo(phone: Phone, message: string) {
  await openTab(phone, 'Chats');
  await text(phone, 'Search chats & messages').tap();
  await fill(phone.screen.getByRole('textfield').last(), message);
  await expect.poll(() => text(phone, message).count(), { timeout: 30_000 }).toBeGreaterThan(1);
  await text(phone, message).last().tap();
  await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible();
  await expect(text(phone, message)).toBeVisible();
}

test('a chat of 800 messages can be read back to the first one', async ({ phones: { alice, bob } }) => {
  test.setTimeout(1_800_000);
  await createAccount(alice, 'Alice');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await bob.screen.keyboard.hide();
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' });
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
  await openChat(bob, 'Alice');
  await wait(3);
  let since = Date.now();
  for (let i = 1; i <= MANY; i++) {
    await send(alice, line(i));
    if (i % 100 === 0) { console.log(`${i} sent, the last hundred in ${Math.round((Date.now() - since) / 1_000)} s`); since = Date.now(); }
  }
  await expect(text(bob, line(MANY))).toBeVisible({ timeout: 60_000 });
  adb(bob, 'shell', 'am', 'force-stop', APP);
  await bob.launchApp(APP);
  await openChat(bob, 'Alice');
  await expect(text(bob, line(MANY))).toBeVisible();
  const seen = await readBack(bob);
  console.log(`${seen.size} seen`);
  // A quick swipe can skip some.
  for (let n = 50; n < MANY; n += 50) expect([...seen].some((s) => Math.abs(s - n) < 25), `lines around ${n}`).toBe(true);
  // A locked phone forgets the key of the older ones, and opens it again.
  await openTab(bob, 'Chats');
  lock(bob);
  await wait(20);
  await unlock(bob);
  adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  const again = await readBack(bob);
  for (let n = 50; n < MANY; n += 50) expect([...again].some((s) => Math.abs(s - n) < 25), `lines around ${n} after locking`).toBe(true);
});

test('the search finds the first of 800 messages', async ({ phones: { bob } }) => {
  await jumpTo(bob, line(1));
});

test('one of the oldest messages can still be edited and deleted, also where it is not loaded', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  // Bob's phone only has the newest messages in memory now.
  adb(bob, 'shell', 'am', 'force-stop', APP);
  await bob.launchApp(APP);
  await openTab(bob, 'Chats');
  await jumpTo(alice, line(5));
  await openActions(alice, line(5));
  await tapAction(alice, 'Edit message');
  await fill(alice.screen.getByRole('textfield').last(), `Changed later ${tag}`);
  await alice.screen.keyboard.hide();
  await text(alice, 'Save changes').tap();
  await expect(text(alice, `Changed later ${tag}`)).toBeVisible();
  await openActions(alice, line(6));
  await tapAction(alice, 'Delete message');
  await text(alice, 'Delete').last().tap();
  await expect(text(alice, line(6))).not.toBeVisible();
  await wait(10);
  await jumpTo(bob, `Changed later ${tag}`);
  await expect(text(bob, 'Message deleted')).toBeVisible();
  for (const n of [5, 6]) await expect(text(bob, line(n))).toHaveCount(0);
});

test('all 800 messages come back after a restore', async ({ phones: { bob } }) => {
  test.setTimeout(900_000);
  await backUp(bob);
  words = await readWords(bob);
  await wait(15);
  emptyPhone(bob);
  await restoreFrom(bob, 'Bob', words, RELAY);
  // The old chat can be read and nothing else, because this is a new phone.
  await text(bob, 'Alice').first().tap({ timeout: 90_000 });
  await expect(text(bob, line(MANY))).toBeVisible({ timeout: 90_000 });
  const seen = await readBack(bob);
  console.log(`${seen.size} seen after the restore`);
  for (let n = 50; n < MANY; n += 50) expect([...seen].some((s) => Math.abs(s - n) < 25), `lines around ${n}`).toBe(true);
  // Also with what was changed long after it was written.
  expect(seen.has(5) || seen.has(6)).toBe(false);
  await jumpTo(bob, `Changed later ${tag}`);
});
