import { execFileSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { APP, expect, serial, test, textsOn, type Phone } from './support/phones';
import { adb, arrivesBelow, lock, notifications, openActions, openChat, openTab, pushFixture, send, servers, setOffline, tapNewestPhoto, text, unlock } from './support/haydn';

// Needs the chat from 1-chat.test.ts and private Quilibrium nodes on this computer, never the public network:
//   HAYDN_QUIL_NODES='10.0.2.2:8340 Qm…,10.0.2.2:8350 Qm…'
const nodes = (process.env.HAYDN_QUIL_NODES ?? '').split(',').filter(Boolean);
/** Their processes on this computer, to freeze them. */
const processes = (process.env.HAYDN_QUIL_PIDS ?? '').split(' ').filter(Boolean).map(Number);
const TITLE = 'Send messages over Quilibrium';
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const open = (phone: Phone) => adb(phone, 'shell', `am start -n ${APP}/.MainActivity`);
/** What the app's test build says about it. */
const log = (phone: Phone) => adb(phone, 'logcat', '-d', '-s', 'HaydnQuilibrium:*').toString();
/** Android 10 sometimes says "failed to clear the 'main' log", and does it the next time. */
const forgetLog = (phone: Phone) => {
  for (let i = 0; i < 4; i++) try { return adb(phone, 'logcat', '-c'); } catch { /* Again. */ }
  return adb(phone, 'logcat', '-c');
};

/** The first one plays Haydn's own node, the others belong to other people. */
const operators = ['Haydn', 'Anna', 'Ben'];

test.skip(!nodes.length || nodes.some((node) => !node.startsWith('10.0.2.2:')), 'no private nodes');

function setNodes(phone: Phone, only = nodes) {
  const known = only.map((node, i) => `${node} ${operators[i] ?? 'Cleo'}`);
  adb(phone, 'shell', `run-as ${APP} sh -c 'echo "${known.join('\\n')}" > files/quilibrium-nodes'`);
}

/** The nodes that took each of this phone's last messages, from what it keeps to send them again. */
function takenBy(phone: Phone): string[][] {
  const folder = mkdtempSync(join(tmpdir(), 'haydn-quil-'));
  try {
    for (const end of ['', '-wal']) {
      const file = execFileSync('adb', ['-s', serial(phone), 'exec-out', 'run-as', APP, 'cat', `no_backup/haydn-quilibrium/quilibrium.sqlite${end}`],
        { maxBuffer: 64 * 1024 * 1024 });
      writeFileSync(join(folder, `q.sqlite${end}`), file);
    }
    const rows = execFileSync('sqlite3', [join(folder, 'q.sqlite'), "SELECT nodes FROM outgoing WHERE nodes != '{}' ORDER BY sequence DESC LIMIT 4"], { encoding: 'utf8' });
    return rows.split('\n').filter(Boolean).map((row) => Object.keys(JSON.parse(row)));
  } finally {
    rmSync(folder, { recursive: true });
  }
}

async function turn(phone: Phone, on: boolean) {
  await phone.screen.keyboard.hide();
  await openTab(phone, 'You');
  const row = text(phone, TITLE);
  for (let i = 0; i < 9 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  // It may have been the other way already.
  for (let i = 0; i < 2; i++) {
    forgetLog(phone);
    await row.tap();
    await expect.poll(() => log(phone)).toMatch(/turned (on|off)/);
    if (log(phone).includes(on ? 'turned on' : 'turned off')) break;
  }
  await openTab(phone, 'Chats');
}

async function talk(from: Phone, to: Phone, message: string, timeout = 30_000) {
  await send(from, message);
  await expect(text(to, message).last()).toBeVisible({ timeout });
}

/** Sends until it goes over the nodes, which both phones first have to agree on. */
async function goesOverNodes(alice: Phone, bob: Phone, timeout = 60_000) {
  const until = Date.now() + timeout;
  for (let i = 0; ; i++) {
    [alice, bob].forEach(forgetLog);
    await talk(alice, bob, `Agreed ${tag} ${i}`);
    await talk(bob, alice, `Yes ${tag} ${i}`);
    if ([alice, bob].every((phone) => log(phone).includes('sent to nodes'))) return;
    if (Date.now() > until) throw new Error(`still over the servers\n${log(alice)}\n${log(bob)}`);
    await wait(3);
  }
}

test.beforeAll(({ phones: { alice, bob } }) => {
  for (const phone of [alice, bob]) setNodes(phone);
});

test('one alone changes nothing, both together move the chat', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  for (const phone of [alice, bob]) {
    adb(phone, 'shell', `am force-stop ${APP}`);
    open(phone);
  }
  await turn(bob, false);
  await turn(alice, true);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await wait(6);
  forgetLog(alice);
  await talk(alice, bob, `Only one ${tag}`);
  await talk(bob, alice, `Only one back ${tag}`);
  expect(log(alice)).not.toContain('sent to nodes');
  await turn(bob, true);
  await openChat(bob, 'Alice');
  await goesOverNodes(alice, bob);
});

test('one copy goes to a node of Haydn, the other to somebody else', async ({ phones: { alice, bob } }) => {
  const ours = nodes[0].split(' ')[0];
  for (const [phone, other, name, back] of [[alice, bob, 'Alice', 'Bob'], [bob, alice, 'Bob', 'Alice']] as const) {
    // While the other app is closed it can't confirm anything, so the message stays in the list.
    adb(other, 'shell', `am force-stop ${APP}`);
    await send(phone, `Kept ${tag} by ${name}`);
    await expect.poll(() => takenBy(phone).filter((by) => by.length > 1).length, { timeout: 30_000 }).toBeGreaterThan(0);
    for (const by of takenBy(phone)) {
      expect(by).toHaveLength(2);
      expect(by.filter((node) => node.includes(ours))).toHaveLength(1);
    }
    open(other);
    await openChat(other, name);
    await expect(text(other, `Kept ${tag} by ${name}`).last()).toBeVisible({ timeout: 30_000 });
    await openChat(phone, back);
  }
});

test('a photo, a reply, a reaction and a long message', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  const long = `Long ${tag} ${'lorem ipsum dolor sit amet '.repeat(60)}end`;
  await send(alice, long);
  await expect(text(bob, /amet end$/).last()).toBeVisible({ timeout: 30_000 });
  await talk(alice, bob, `Answer me ${tag}`);
  await openActions(bob, `Answer me ${tag}`);
  await text(bob, '❤️').tap();
  await expect(text(alice, /^❤️/).last()).toBeVisible({ timeout: 30_000 });
  await openActions(bob, `Answer me ${tag}`);
  await bob.screen.getByLabel('Reply to message').tap();
  await talk(bob, alice, `Answered ${tag}`);
  await alice.screen.keyboard.hide();
  pushFixture(alice, 'photo.png', `/sdcard/Pictures/quil-${tag}.png`);
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await tapNewestPhoto(alice);
  await arrivesBelow(bob, bob.screen.getByLabel('Photo', { exact: true }), `Answered ${tag}`);
});

test('the chat goes on while no server of Haydn answers', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  servers('stop', 'relay');
  servers('stop', 'relay2');
  try {
    await wait(20);
    [alice, bob].forEach(forgetLog);
    await talk(alice, bob, `No server ${tag}`, 60_000);
    await talk(bob, alice, `None here either ${tag}`, 60_000);
    expect(log(alice)).toContain('sent to nodes');
    // Also after a restart of the app.
    adb(bob, 'shell', `am force-stop ${APP}`);
    await talk(alice, bob, `While you were closed ${tag}`, 0).catch(() => undefined);
    open(bob);
    await openChat(bob, 'Alice');
    await expect(text(bob, `While you were closed ${tag}`).last()).toBeVisible({ timeout: 60_000 });
  } finally {
    servers('servers');
  }
  await talk(bob, alice, `They are back ${tag}`, 60_000);
});

test('a phone that was offline reads everything in order', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  setOffline(bob, true);
  try {
    for (let i = 1; i <= 5; i++) await send(alice, `Queue ${tag} ${i}`);
    await send(bob, `From offline ${tag}`);
  } finally {
    setOffline(bob, false);
  }
  await expect(text(bob, `Queue ${tag} 5`).last()).toBeVisible({ timeout: 60_000 });
  await bob.screen.keyboard.hide();
  // One after the other, because the phone refuses many questions at once.
  const tops: number[] = [];
  for (let i = 1; i <= 5; i++) tops.push((await text(bob, `Queue ${tag} ${i}`).last().boundingBox())!.y);
  expect(tops).toEqual([...tops].sort((a, b) => a - b));
  await expect(text(alice, `From offline ${tag}`).last()).toBeVisible({ timeout: 60_000 });
});

test('any node can stop answering, and all of them', async ({ phones: { alice, bob } }) => {
  test.skip(processes.length !== nodes.length, 'no processes to freeze');
  test.setTimeout(420_000);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  try {
    for (const [i, node] of processes.entries()) {
      process.kill(node, 'SIGSTOP');
      await talk(alice, bob, `Without node ${i} ${tag}`, 45_000);
      await talk(bob, alice, `Also without ${i} ${tag}`, 45_000);
      process.kill(node, 'SIGCONT');
    }
    processes.forEach((node) => process.kill(node, 'SIGSTOP'));
    [alice, bob].forEach(forgetLog);
    await talk(alice, bob, `Without any node ${tag}`, 60_000);
    await talk(bob, alice, `Me too ${tag}`, 60_000);
    expect(log(alice)).toContain('sent by server');
  } finally {
    processes.forEach((node) => process.kill(node, 'SIGCONT'));
  }
  // One that didn't answer gets a pause.
  await goesOverNodes(alice, bob, 120_000);
});

test('a chat that moves to other nodes still gets what lies on the old ones', async ({ phones: { alice, bob } }) => {
  test.setTimeout(480_000);
  try {
    // Each of them once, because only the one who owns the chat chooses the nodes.
    for (const [reader, writer, name, back] of [[alice, bob, 'Bob', 'Alice'], [bob, alice, 'Alice', 'Bob']] as const) {
      for (const phone of [alice, bob]) {
        adb(phone, 'shell', `am force-stop ${APP}`);
        setNodes(phone, nodes.slice(0, 2));
        open(phone);
      }
      await openChat(alice, 'Bob');
      await openChat(bob, 'Alice');
      await goesOverNodes(alice, bob, 90_000);
      adb(reader, 'shell', `am force-stop ${APP}`);
      const message = `Before the move ${tag} for ${back}`;
      await send(writer, message);
      await expect.poll(() => takenBy(writer).filter((by) => by.length > 1).length, { timeout: 90_000 }).toBeGreaterThan(0);
      adb(writer, 'shell', `am force-stop ${APP}`);
      setNodes(reader, nodes.slice(2));
      open(reader);
      await openChat(reader, name);
      await expect(text(reader, message)).toHaveCount(1, { timeout: 30_000 });
    }
  } finally {
    for (const phone of [alice, bob]) {
      adb(phone, 'shell', `am force-stop ${APP}`);
      setNodes(phone);
      open(phone);
    }
  }
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await goesOverNodes(alice, bob, 90_000);
});

test('calls ring, connect and end', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  for (const kind of ['Audio', 'Video']) {
    await alice.screen.getByLabel(`${kind} call`).tap();
    await expect(text(bob, 'Incoming call')).toBeVisible({ timeout: 30_000 });
    await bob.screen.getByLabel(`Answer with ${kind.toLowerCase()}`).tap();
    for (const phone of [alice, bob]) await expect(text(phone, /^\d\d:\d\d$/)).toBeVisible({ timeout: 40_000 });
    await alice.screen.getByLabel('End call').tap();
    for (const phone of [alice, bob]) await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 30_000 });
  }
});

test('turned off, it goes over the servers again', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await turn(bob, false);
  await openChat(bob, 'Alice');
  await openChat(alice, 'Bob');
  await wait(8);
  [alice, bob].forEach(forgetLog);
  await talk(alice, bob, `Servers ${tag}`);
  await talk(bob, alice, `Servers too ${tag}`);
  for (const phone of [alice, bob]) expect(log(phone)).not.toContain('sent to nodes');
  // For the tests after this.
  await turn(bob, true);
  await openChat(bob, 'Alice');
  await goesOverNodes(alice, bob);
});

test('turned off while the other phone is away, nothing stays behind on the nodes', async ({ phones: { alice, bob } }) => {
  test.skip(processes.length !== nodes.length, 'no processes to freeze');
  test.setTimeout(300_000);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  setOffline(bob, true);
  try {
    forgetLog(alice);
    await send(alice, `Left behind ${tag}`);
    await expect.poll(() => log(alice), { timeout: 60_000 }).toContain('sent to nodes');
    await turn(alice, false);
    await openChat(alice, 'Bob');
    await expect.poll(() => log(alice), { timeout: 90_000 }).toContain('handed over');
    // As if they had forgotten it.
    processes.forEach((node) => process.kill(node, 'SIGSTOP'));
    setOffline(bob, false);
    await expect(text(bob, `Left behind ${tag}`)).toHaveCount(1, { timeout: 90_000 });
  } finally {
    setOffline(bob, false);
    processes.forEach((node) => process.kill(node, 'SIGCONT'));
  }
  await turn(alice, true);
  await openChat(alice, 'Bob');
  await goesOverNodes(alice, bob, 120_000);
});

test('a group goes over it too, and a locked phone still hears of a message', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(alice, 'Chats');
  await openTab(bob, 'Chats');
  const group = text(alice, /^Trip \w{4}$/).first();
  test.skip(!(await group.isVisible()), 'needs the group from 4-groups-spaces.test.ts');
  const name = textsOn(alice).match(/^Trip \w{4}$/m)![0];
  await openChat(alice, name);
  await openChat(bob, name);
  [alice, bob].forEach(forgetLog);
  await talk(alice, bob, `To the group ${tag}`);
  await talk(bob, alice, `From the group ${tag}`);
  for (const phone of [alice, bob]) expect(log(phone)).toContain('sent to nodes');
  await openChat(alice, 'Bob');
  lock(bob);
  try {
    await wait(8);
    await send(alice, `While locked ${tag}`);
    await expect.poll(() => notifications(bob), { timeout: 40_000 }).toMatch(/Haydn|message/i);
  } finally {
    await unlock(bob);
  }
  await openChat(bob, 'Alice');
  await expect(text(bob, `While locked ${tag}`).last()).toBeVisible({ timeout: 30_000 });
});
