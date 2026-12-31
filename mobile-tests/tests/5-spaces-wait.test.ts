import { APP, expect, test, type Phone } from './support/phones';
import { adb, allow, notifications, openActions, openClub, openTab, send, text } from './support/haydn';

/*
 * Needs the Space from 4-groups-spaces.test.ts, which Alice owns and Bob has joined. After a start, Bob's phone leaves the
 * Space's server alone for a while. The file `spaces-wait` makes that 50 to 60 seconds instead of 1 to 15 minutes. All other
 * tests have the file `records-soon`, and then nothing waits.
 */
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((next) => setTimeout(next, seconds * 1_000));
const file = (phone: Phone, command: string) => adb(phone, 'shell', `run-as ${APP} sh -c 'mkdir -p files; ${command}'`);
const MENTIONED = 'Somebody mentioned you in a Space';
test.describe.configure({ mode: 'serial' });
test.setTimeout(240_000);

test.beforeAll(({ phones: { alice, bob } }) => { [alice, bob].forEach(allow); file(bob, 'echo 50 60 > files/spaces-wait'); });
test.afterAll(async ({ phones: { bob } }) => {
  file(bob, 'rm -f files/spaces-wait');
  adb(bob, 'shell', `am force-stop ${APP}`);
  await bob.launchApp(APP);
});

/** Starts Haydn anew. It must open on the chats, or the Spaces would be asked at once. */
async function startAnew(bob: Phone) {
  await openTab(bob, 'Chats');
  adb(bob, 'shell', `am force-stop ${APP}`);
  await bob.launchApp(APP);
  await expect(text(bob, 'Chats').first()).toBeVisible({ timeout: 30_000 });
  return Date.now();
}

/** Alice answers a post of Bob's, which alerts him. */
async function mention(alice: Phone, what: string) {
  await openActions(alice, `Ask me ${tag}`);
  await alice.screen.getByLabel('Reply to message').tap();
  await send(alice, `${what} ${tag}`);
}

test('after a start, an alert from a Space waits', async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) { await phone.launchApp(APP); await openClub(phone); }
  await send(bob, `Ask me ${tag}`);
  await expect(text(alice, `Ask me ${tag}`)).toBeVisible({ timeout: 30_000 });
  const began = await startAnew(bob);
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await mention(alice, 'Early');
  while (Date.now() - began < 40_000) {
    expect(notifications(bob)).not.toContain('in a Space');
    await wait(3);
  }
  await expect.poll(() => notifications(bob), { timeout: 60_000 }).toContain(MENTIONED);
});

test('whoever opens the Spaces doesn’t wait', async ({ phones: { alice, bob } }) => {
  await bob.launchApp(APP);
  const began = await startAnew(bob);
  await openTab(bob, 'Spaces');
  await expect(text(bob, `Early ${tag}`)).toBeVisible({ timeout: 20_000 });
  adb(bob, 'shell', 'input keyevent KEYCODE_HOME');
  await wait(3);
  await mention(alice, 'At once');
  await expect.poll(() => notifications(bob), { timeout: 20_000 }).toContain(MENTIONED);
  expect(Date.now() - began).toBeLessThan(50_000);
});
