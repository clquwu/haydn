import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, openTab, send, text } from './support/haydn';

// Measures groups of the sizes in HAYDN_GROUP_SIZES, such as 8,32,100,250. Needs the chat from 1-chat.test.ts, and a test build, which adds people who don't exist.
const tag = Date.now().toString(36).slice(-4);
const SIZES = (process.env.HAYDN_GROUP_SIZES ?? '').split(',').filter(Boolean).map(Number);
const out: Record<string, unknown>[] = [];

const pid = (phone: Phone) => adb(phone, 'shell', `pidof ${APP}`).trim();
/** CPU time of the app so far, in milliseconds. */
const cpu = (phone: Phone) => {
  const s = adb(phone, 'shell', `cat /proc/${pid(phone)}/stat`).split(') ')[1].split(' ');
  return (Number(s[11]) + Number(s[12])) * 10;
};
const memory = (phone: Phone) => Number(/TOTAL PSS:\s+(\d+)/.exec(adb(phone, 'shell', `dumpsys meminfo ${APP}`))?.[1] ?? 0) / 1024;
const median = (list: number[]) => [...list].sort((a, b) => a - b)[Math.floor(list.length / 2)];
const log = (phone: Phone) => adb(phone, 'shell', 'logcat -d -s HaydnGroups:I').split('\n').filter((l) => l.includes('people: change')).map((l) => l.replace(/.*HaydnGroups: /, '').trim());

for (const size of SIZES) {
  test(`a group of ${size}`, async ({ phones: { alice, bob } }) => {
    test.setTimeout(300_000);
    adb(alice, 'shell', `run-as ${APP} sh -c 'echo ${size - 2} > files/group-extra'`);
    for (const phone of [alice, bob]) await openTab(phone, 'Chats');
    await alice.screen.getByLabel('New chat').tap();
    await text(alice, 'New group').first().tap();
    await fill(alice.screen.getByRole('textfield').first(), `Size ${size} ${tag}`);
    await alice.screen.keyboard.hide();
    await text(alice, 'Bob').last().tap();
    adb(alice, 'shell', 'logcat -c');
    const start = Date.now();
    await text(alice, 'Create group').last().tap();
    await expect(text(bob, `Size ${size} ${tag}`).first()).toBeVisible({ timeout: 60_000 });
    const made = Date.now() - start;
    await text(bob, `Size ${size} ${tag}`).first().tap();
    const before = { a: cpu(alice), b: cpu(bob) };
    const times: number[] = [];
    for (let n = 1; n <= 10; n++) {
      const [from, to] = n % 2 ? [alice, bob] : [bob, alice];
      const what = `Message ${n} of ${size} ${tag}`;
      await send(from, what);
      const sent = Date.now();
      await expect(text(to, what)).toBeVisible({ timeout: 30_000 });
      times.push(Date.now() - sent);
    }
    const used = { a: cpu(alice) - before.a, b: cpu(bob) - before.b };
    await alice.screen.getByLabel('Chat info').tap();
    const opened = Date.now();
    await expect(text(alice, `${size} people`)).toBeVisible();
    const sheet = Date.now() - opened;
    await alice.screen.getByLabel('Remove Person 1', { exact: true }).tap();
    await text(alice, 'Remove', { exact: true }).last().tap();
    await expect(text(bob, 'Person 1 is no longer in this group.')).toBeVisible({ timeout: 60_000 });
    await alice.screen.getByLabel('Close chat info').tap();
    out.push({ size, madeMs: made, messageMs: median(times), slowestMs: Math.max(...times), cpuPerMessageMs: { alice: used.a / 10, bob: used.b / 10 }, sheetMs: sheet, memoryMB: { alice: Math.round(memory(alice)), bob: Math.round(memory(bob)) }, changes: log(alice) });
    console.log(JSON.stringify(out.at(-1)));
  });
}

test.afterAll(async ({ phones: { alice } }) => { adb(alice, 'shell', `run-as ${APP} rm -f files/group-extra`); });
