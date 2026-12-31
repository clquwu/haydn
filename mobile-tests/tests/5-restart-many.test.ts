import { APP, expect, test, type Phone } from './support/phones';
import { adb, lock, openChat, text, unlock } from './support/haydn';
import { keepIfSlow } from './support/slow';

// Needs the chat from 1-chat.test.ts. Does a message always come soon after opening the app? HAYDN_RESTARTS: how often (8).
const times = Number(process.env.HAYDN_RESTARTS ?? 8);
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const SLOW_MS = 10_000;

const WHEN = ['while it is closed', 'at the moment it opens', 'while it connects', 'while the screen is off'] as const;
const taken: { n: number; when: string; ms: number }[] = [];

const nowOn = (phone: Phone) => Number(adb(phone, 'shell', 'date +%s%3N').toString().trim());

test.beforeAll(async ({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) adb(phone, 'logcat', '-G', '8M');
  await openChat(alice, 'Bob');
});

test(`${times} times, a message that was sent around opening the app is there soon`, async ({ phones: { alice, bob } }) => {
  test.setTimeout(times * 120_000);
  const start = `am start -n ${APP}/.MainActivity`;
  for (let n = 1; n <= times; n++) {
    const when = WHEN[(n - 1) % WHEN.length];
    const words = `R${n} ${tag}`;
    const field = alice.screen.getByRole('textfield').last();
    await field.fill(words);
    const button = alice.screen.getByLabel('Send message');
    await expect(button).toBeVisible();
    // The keyboard moves it.
    await wait(1);
    const box = (await button.boundingBox())!;
    // Without the test tool in between, so that nothing holds up the tap.
    const tap = () => adb(alice, 'shell', `input tap ${Math.round(box.x + box.width / 2)} ${Math.round(box.y + box.height / 2)}`);

    adb(bob, 'shell', `am force-stop ${APP}`);
    // How long it was closed differs, also longer than a server holds a question.
    await wait([1, 4, 10, 2, 40][n % 5]);
    let opened = 0;
    if (when === 'while it is closed') { tap(); await wait(2); opened = Date.now(); adb(bob, 'shell', start); }
    if (when === 'at the moment it opens') { opened = Date.now(); adb(bob, 'shell', start); tap(); }
    if (when === 'while it connects') { adb(bob, 'shell', start); await wait(0.3 + (n % 3) * 0.6); opened = Date.now(); tap(); }
    if (when === 'while the screen is off') {
      adb(bob, 'shell', start);
      await wait(3);
      lock(bob);
      await wait(4);
      tap();
      await wait(6);
      await unlock(bob);
      opened = Date.now();
      adb(bob, 'shell', start);
    }
    const clock = nowOn(bob);
    let there = true;
    await expect(text(bob, new RegExp(words)).first()).toBeVisible({ timeout: 60_000 }).catch(() => { there = false; });
    const ms = Date.now() - opened;
    taken.push({ n, when, ms: there ? ms : Infinity });
    console.log(`RESTART ${n} ${when}: ${there ? `${ms} ms` : 'NOT THERE after 60 s'} (Bob's clock at opening about ${clock})`);
    keepIfSlow(`restart ${n} ${when}`, ms, { alice, bob });
    await expect(text(alice, words).last()).toBeVisible();
  }
  for (const when of WHEN) {
    const all = taken.filter((one) => one.when === when).map((one) => one.ms).sort((a, b) => a - b);
    if (all.length) console.log(`RESTARTS ${when}: ${all.length} times, half within ${all[Math.floor(all.length / 2)]} ms, slowest ${all.at(-1)} ms`);
  }
  expect(taken.filter((one) => one.ms > SLOW_MS), 'slower than 10 seconds').toEqual([]);
});
