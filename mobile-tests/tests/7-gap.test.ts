import { APP, expect, test, type Phone } from './support/phones';
import { adb, openChat, openTab, send, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts. Two pieces of older messages are stored from 1,000 messages on. Takes about 15 minutes.
const MANY = 1_004;
const FAILED = 'Couldn’t load older messages. Try again';
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const shell = (phone: Phone, command: string) => adb(phone, 'shell', `run-as ${APP} sh -c "${command}"`).trim();

async function lines(phone: Phone) {
  const found = JSON.stringify(await phone.screen.viewTree()).matchAll(new RegExp(`Line (\\d+) ${tag}`, 'g'));
  return [...new Set([...found].map((m) => Number(m[1])))].sort((a, b) => a - b);
}

test('older messages that could not be read for a while fill the gap later', async ({ phones: { alice, bob } }) => {
  test.setTimeout(2_400_000);
  for (const [phone, other] of [[alice, 'Bob'], [bob, 'Alice']] as const) { await openTab(phone, 'Chats'); await openChat(phone, other); }
  const write = async (phone: Phone, first: number) => { for (let i = first; i <= MANY; i += 2) await send(phone, `Line ${i} ${tag}`); };
  await Promise.all([write(alice, 1), write(bob, 2)]);
  await wait(20);

  adb(bob, 'shell', 'am', 'force-stop', APP);
  const pages = shell(bob, "find . -name 'history.*.enc' | xargs ls -t").split(/\s+/);
  console.log(`${pages.length} pieces seen in the files`);
  expect(pages.length).toBeGreaterThanOrEqual(2);
  // The newest of the older pieces, so that what comes next is even older.
  shell(bob, `chmod 000 ${pages[0]}`);
  try {
    await bob.launchApp(APP);
    await openTab(bob, 'Chats');
    await openChat(bob, 'Alice');
    // The rest loads by itself, up to what can't be read.
    const older = text(bob, FAILED).first();
    for (let i = 0; i < 150 && !(await older.isVisible()); i++) await bob.screen.swipe('down');
    await expect(older).toBeVisible();
    const around = await lines(bob);
    await bob.screen.swipe('down');
    around.push(...await lines(bob));
    around.sort((a, b) => a - b);
    const jump = Math.max(...around.slice(1).map((n, i) => n - around[i]));
    console.log(`around the gap: ${around.join(' ')}, ${jump} missing, seen while a piece can't be read`);
    expect(jump).toBeGreaterThan(150);
  } finally {
    shell(bob, `chmod 600 ${pages[0]}`);
  }
  // The one at the gap, coming from below.
  for (let i = 0; i < 3; i++) await bob.screen.swipe('up');
  const button = text(bob, FAILED).last();
  for (let i = 0; i < 10 && !(await button.isVisible()); i++) await bob.screen.swipe('down');
  await button.tap();
  await wait(3);
  const seen = new Set<number>();
  // What fills the gap can be below or above what is on the screen. One phone may write faster, so the end can be hundreds
  // of lines of the other one. So from the real end up, where nothing moves any more.
  let before = '';
  for (let i = 0, still = 0; i < 400 && still < 4; i++) {
    await bob.screen.swipe('up');
    const now = (await lines(bob)).join(' ');
    still = now === before ? still + 1 : 0;
    before = now;
  }
  expect((await lines(bob)).some((n) => n > MANY - 4)).toBe(true);
  for (let i = 0; i < 600 && !(seen.has(1) && seen.has(2)); i++) {
    for (const n of await lines(bob)) seen.add(n);
    // Everything is loaded, unless there are messages from before this test in another piece.
    await bob.screen.swipe('down');
  }
  const missing = Array.from({ length: MANY }, (_, i) => i + 1).filter((n) => !seen.has(n));
  console.log(`${seen.size} seen, ${missing.length} of ${MANY} not: ${missing.slice(0, 40).join(' ')}`);
  expect(missing.length).toBeLessThan(15);
});
