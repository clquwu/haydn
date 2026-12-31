import { writeFileSync } from 'node:fs';
import { APP, expect } from './support/phones';
import { adb, fill, openTab, send, text } from './support/haydn';
import { REAL_APP, type RealPhone } from './support/real';
import { befriendRealPhone, onRealPhone, test } from './support/real-phones';

// By hand, like real-phone.test.ts. Nobody has to touch the phone. Measures large groups with a real phone, once as their owner
// and once as a member. All others in them don't exist: a test build adds them if `group-extra` is in its folder.
// Set HAYDN_GROUP_SIZES=8,32,100,250.
const SIZES = (process.env.HAYDN_GROUP_SIZES ?? '').split(',').filter(Boolean).map(Number);
const MESSAGES = 10;
const tag = Date.now().toString(36).slice(-4);
const out: Record<string, unknown>[] = [];
const median = (list: number[]) => [...list].sort((a, b) => a - b)[Math.floor(list.length / 2)];

/** The CPU time of the app so far in milliseconds, or null where Android doesn't tell. */
function cpu(real: RealPhone) {
  const stat = real.shell(`cat /proc/$(pidof ${REAL_APP})/stat 2>/dev/null || true`).split(') ')[1]?.split(' ');
  return stat ? (Number(stat[11]) + Number(stat[12])) * 10 : null;
}
const memory = (real: RealPhone) => Math.round(Number(/TOTAL PSS:\s+(\d+)/.exec(real.shell(`dumpsys meminfo ${REAL_APP}`))?.[1] ?? 0) / 1024);

onRealPhone();
test.skip(!SIZES.length, 'Set HAYDN_GROUP_SIZES once the app has large groups');

test('the real phone and the emulator know each other', async ({ phones: { alice, real } }) => {
  test.setTimeout(240_000);
  await befriendRealPhone(alice, real);
});

for (const size of SIZES) for (const owner of ['real', 'alice'] as const) {
  test(`a group of ${size}, owned by the ${owner === 'real' ? 'real phone' : 'emulator'}`, async ({ phones: { alice, real } }) => {
    test.setTimeout(420_000);
    const name = `Size ${size} ${owner} ${tag}`;
    // From the chat of the test before.
    await openTab(alice, 'Chats');
    for (let i = 0; i < 3 && !real.find('New chat').length; i++) {
      if (real.find('Close chat info').length) await real.tap('Close chat info');
      else if (real.find('Back').length) await real.tap('Back');
      await real.hideKeyboard();
    }
    const start = Date.now();
    let created = start;
    if (owner === 'real') {
      real.leave('group-extra', String(size - 2));
      await real.tap('New chat');
      await real.tap('New group');
      await real.type(0, name);
      await real.hideKeyboard();
      await real.tap('Alice');
      created = Date.now();
      await real.tap('Create group');
      await expect(text(alice, name).first()).toBeVisible({ timeout: 120_000 });
    } else {
      adb(alice, 'shell', `run-as ${APP} sh -c 'echo ${size - 2} > files/group-extra'`);
      await alice.screen.getByLabel('New chat').tap();
      await text(alice, 'New group').first().tap();
      await fill(alice.screen.getByRole('textfield').first(), name);
      await alice.screen.keyboard.hide();
      await text(alice, 'Rita').last().tap();
      created = Date.now();
      await text(alice, 'Create group').last().tap();
      await real.see(name, 120);
    }
    const madeMs = Date.now() - created;
    if (owner === 'real') await text(alice, name).first().tap();
    else await real.tap(name);
    await real.see('Attach photo or file');

    const before = cpu(real);
    const [arrives, leaves]: number[][] = [[], []];
    for (let n = 1; n <= MESSAGES; n++) {
      const what = `Message ${n} of ${size} ${tag}`;
      // Reading the screen of the real phone takes about a second, which is in its numbers.
      if (n % 2) {
        await send(alice, what);
        const sent = Date.now();
        await real.see(what, 60);
        arrives.push(Date.now() - sent);
      } else {
        const sent = Date.now();
        await real.send(what);
        await expect(text(alice, what)).toBeVisible({ timeout: 60_000 });
        leaves.push(Date.now() - sent);
      }
    }
    const after = cpu(real);
    await real.hideKeyboard();
    const opened = Date.now();
    await real.tap('Chat info');
    await real.see(`${size} people`);
    const sheetMs = Date.now() - opened;

    if (owner === 'real') {
      await real.scrollTo('Remove Person 1');
      await real.tap('Remove Person 1');
      await real.tap('Remove');
      await expect(text(alice, 'Person 1 is no longer in this group.')).toBeVisible({ timeout: 90_000 });
    }
    await real.tap('Close chat info');
    if (owner === 'alice') {
      await alice.screen.keyboard.hide();
      await alice.screen.getByLabel('Chat info').tap();
      await alice.screen.getByLabel('Remove Person 1', { exact: true }).tap();
      await text(alice, 'Remove', { exact: true }).last().tap();
      await real.see('Person 1 is no longer in this group.', 90);
      await alice.screen.getByLabel('Close chat info').tap();
    }
    out.push({
      size, owner, madeMs, arrivesMs: median(arrives), sendsMs: median(leaves), sheetMs, memoryMB: memory(real),
      cpuPerMessageMs: before === null || after === null ? null : (after - before) / MESSAGES,
      changes: real.shell('logcat -d -s HaydnGroups:I').split('\n').filter((l) => l.includes('people: change')).slice(-2).map((l) => l.replace(/.*HaydnGroups: /, '').trim()),
    });
    writeFileSync(test.info().outputPath('../real-group-sizes.json'), JSON.stringify(out, null, 1));
    console.log(`Real phone: seen in a group ${JSON.stringify(out.at(-1))}`);
  });
}

test.afterAll(async ({ phones: { alice, real } }) => {
  real.leave('group-extra', null);
  adb(alice, 'shell', `run-as ${APP} rm -f files/group-extra`);
});
