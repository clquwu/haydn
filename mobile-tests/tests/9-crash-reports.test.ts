import { APP, expect, test, type Phone } from './support/phones';
import { adb, createAccount, settingsRow, startOver, tapInSheet, text } from './support/haydn';
import { address, localServers } from './support/local-servers';

// Needs an app that was built with -Phaydn.crashServer=http://127.0.0.1:8801 -Phaydn.crashForwarders=http://127.0.0.1:8802.
// Starts over with new accounts, and stops its own servers.
const [KEEPS, PASSES_ON] = [8801, 8802];
const { start, stop, allow, cutOff, ask, stopAll } = localServers('crashes');
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const QUESTION = 'Haydn closed unexpectedly';

const crash = (phone: Phone, kind: string) => adb(phone, 'shell', `am broadcast -n ${APP}/.CrashTest --es kind ${kind}`);
// The way the home screen does it. For anything else, such as an invite, the question would wait.
const open = (phone: Phone) => adb(phone, 'shell', `am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${APP}/.MainActivity`);
const arrived = () => Number(ask(KEEPS, 'SELECT COUNT(*) FROM reports', 'crash-reports.sqlite3'));
const reports = () => ask(KEEPS, 'SELECT report FROM reports', 'crash-reports.sqlite3');

test.skip(!process.env.HAYDN_CRASH_APP, 'Set HAYDN_CRASH_APP=1 once the phones have an app that sends reports to these servers');
test.beforeAll(async ({ phones: { alice, bob } }) => {
  process.env.HAYDN_CRASH_REPORTS = '1';
  await start(KEEPS, PASSES_ON);
  await start(PASSES_ON, KEEPS);
  await startOver(alice, bob);
  for (const port of [KEEPS, PASSES_ON]) allow(alice, port);
});
test.afterAll(stopAll);

for (const [kind, comesAtOnce] of [['code', true], ['background', true], ['memory', true], ['native', false]] as const) {
  test(`a crash (${kind}) is reported once somebody says yes, without what the error says`, async ({ phones: { alice } }) => {
    const before = arrived();
    open(alice);
    await wait(3);
    crash(alice, kind);
    if (!comesAtOnce) {
      await wait(3);
      open(alice);
    }
    await expect(text(alice, QUESTION)).toBeVisible({ timeout: 30_000 });
    await text(alice, 'See what’s in it').tap();
    await expect(text(alice, /^App: /)).toBeVisible();
    expect(arrived()).toBe(before);
    await text(alice, /^Send$/).tap();
    await expect.poll(arrived, { timeout: 60_000 }).toBe(before + 1);
    expect(reports()).not.toMatch(/Alice|4f1c2ab39d4c|relay\.example|abandon/);
  });
}

test('somebody who says no isn’t asked again about the same crash', async ({ phones: { alice } }) => {
  await startOver(alice);
  const before = arrived();
  open(alice);
  await wait(3);
  crash(alice, 'code');
  await text(alice, 'Don’t send').tap();
  for (let i = 0; i < 2; i++) {
    open(alice);
    await wait(4);
    await expect(text(alice, QUESTION)).toHaveCount(0);
    if (!i) crash(alice, 'code');
    await wait(4);
  }
  expect(arrived()).toBe(before);
});

test('a report waits until the servers can be reached', async ({ phones: { alice } }) => {
  await startOver(alice);
  const before = arrived();
  for (const port of [KEEPS, PASSES_ON]) cutOff(alice, port);
  open(alice);
  await wait(3);
  crash(alice, 'background');
  await text(alice, /^Send$/).tap();
  await wait(8);
  expect(arrived()).toBe(before);
  for (const port of [KEEPS, PASSES_ON]) allow(alice, port);
  // Android would try again after a minute.
  adb(alice, 'shell', `cmd jobscheduler run -f ${APP} 71`);
  await expect.poll(arrived, { timeout: 90_000 }).toBe(before + 1);
});

test('the question also works when Haydn fails at every start, and doesn’t open it again', async ({ phones: { alice } }) => {
  await startOver(alice);
  const before = arrived();
  open(alice);
  await wait(3);
  crash(alice, 'every-start');
  try {
    adb(alice, 'shell', `am force-stop ${APP}`);
    open(alice);
    await text(alice, /^Send$/).tap();
    await expect.poll(arrived, { timeout: 60_000 }).toBe(before + 1);
    await expect(text(alice, QUESTION)).toHaveCount(0);
  } finally {
    crash(alice, 'no-more');
  }
});

test('the settings can turn the question off, and send without asking', async ({ phones: { alice } }) => {
  test.setTimeout(200_000);
  await startOver(alice);
  await createAccount(alice, 'Alice');
  const choose = async (choice: RegExp, kept: string) => {
    if (!(await text(alice, choice).last().isVisible())) await (await settingsRow(alice, 'Crash reports')).tap();
    await wait(1);
    // At the lower edge a tap would land on the phone's own buttons and close the settings.
    await tapInSheet(alice, text(alice, choice).last());
    await expect.poll(() => adb(alice, 'shell', `run-as ${APP} cat no_backup/haydn-crash/choice`).trim()).toBe(kept);
  };
  const before = arrived();
  await choose(/^Never$/, 'NEVER');
  crash(alice, 'code');
  await wait(4);
  open(alice);
  await wait(4);
  await expect(text(alice, QUESTION)).toHaveCount(0);
  await choose(/^Always send$/, 'ALWAYS');
  expect(arrived()).toBe(before);
  crash(alice, 'background');
  await wait(3);
  // Haydn is closed now, and Android can let such a job wait for half an hour.
  try { adb(alice, 'shell', `cmd jobscheduler run -f ${APP} 71`); } catch { /* It ran already. */ }
  await expect.poll(arrived, { timeout: 60_000 }).toBe(before + 1);
});
