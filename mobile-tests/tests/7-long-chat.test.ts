import { APP, expect, test, type Phone } from './support/phones';
import { adb, createAccount, enterPin, fill, inviteLink, openChat, openTab, send, startOver, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';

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
  let loads = 0;
  for (let i = 0; i < 400; i++) {
    for (const [, n] of JSON.stringify(await phone.screen.viewTree()).matchAll(new RegExp(`Line (\\d+) ${tag}`, 'g'))) seen.add(Number(n));
    if (await text(phone, line(1)).isVisible()) return { seen, loads };
    const older = text(phone, 'Load older messages').first();
    if (await older.isVisible()) { await older.tap(); loads++; await wait(1.5); } else await phone.screen.swipe('down');
  }
  throw new Error(`The first message was not found, only ${seen.size} others, the oldest is ${Math.min(...seen)}`);
}

test('a chat of 800 messages can be read back to the first one', async ({ phones: { alice, bob } }) => {
  test.setTimeout(1_800_000);
  await createAccount(alice, 'Alice');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await bob.screen.keyboard.hide();
  await expect(text(bob, 'Continue & send hello')).toBeVisible();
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
  const { seen, loads } = await readBack(bob);
  console.log(`${seen.size} seen, older ones loaded ${loads} times`);
  // A quick swipe can skip some.
  for (let n = 50; n < MANY; n += 50) expect([...seen].some((s) => Math.abs(s - n) < 25), `lines around ${n}`).toBe(true);
});

test('the search finds the first of 800 messages', async ({ phones: { bob } }) => {
  await openTab(bob, 'Chats');
  await text(bob, 'Search chats & messages').tap();
  await fill(bob.screen.getByRole('textfield').last(), line(1));
  await expect.poll(() => text(bob, line(1)).count(), { timeout: 30_000 }).toBeGreaterThan(1);
  await text(bob, line(1)).last().tap();
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
  await expect(text(bob, line(1))).toBeVisible();
});

test('all 800 messages come back after a restore', async ({ phones: { bob } }) => {
  test.setTimeout(900_000);
  await openTab(bob, 'You');
  const button = text(bob, 'Back up messages now');
  for (let i = 0; i < 6 && !(await button.isVisible()); i++) await bob.screen.swipe('up');
  await button.tap();
  await enterPin(bob, () => text(bob, /^Backed up \d+ new message|^Message backup is up to date/).isVisible());
  words = await readWords(bob);
  await wait(15);
  emptyPhone(bob);
  await restoreFrom(bob, 'Bob', words, RELAY);
  // The old chat can be read and nothing else, because this is a new phone.
  await text(bob, 'Alice').first().tap({ timeout: 90_000 });
  await expect(text(bob, line(MANY))).toBeVisible({ timeout: 90_000 });
  const { seen, loads } = await readBack(bob);
  console.log(`${seen.size} seen after the restore, older ones loaded ${loads} times`);
  for (let n = 50; n < MANY; n += 50) expect([...seen].some((s) => Math.abs(s - n) < 25), `lines around ${n}`).toBe(true);
});
