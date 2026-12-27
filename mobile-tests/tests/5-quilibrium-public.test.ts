import { APP, expect, test, type Phone } from './support/phones';
import { adb, openChat, send, setOffline, text } from './support/haydn';
import { forgetLog, goesOverNodes, log, open, talk, turn, writeNodes } from './support/quilibrium';

// A small test over PUBLIC Quilibrium nodes of other people. Never run it without the owner's approval: they see this
// computer's IP address. Needs the chat from 1-chat.test.ts, with throwaway accounts. It sends about 40 short messages.
//   HAYDN_QUIL_PUBLIC='HOST:PORT Qm… operator,…'
const nodes = (process.env.HAYDN_QUIL_PUBLIC ?? '').split(',').filter(Boolean);
const tag = Date.now().toString(36).slice(-4);

test.skip(nodes.length < 2, 'no public nodes named');

async function restart(phone: Phone, known: string[]) {
  adb(phone, 'shell', `am force-stop ${APP}`);
  writeNodes(phone, known);
  open(phone);
}

async function overNodes(from: Phone, to: Phone, message: string) {
  forgetLog(from);
  const start = Date.now();
  await talk(from, to, message, 60_000);
  const took = Date.now() - start;
  await expect.poll(() => log(from)).toContain('sent to nodes');
  return took;
}

test('a chat goes over public nodes, both ways', async ({ phones: { alice, bob } }) => {
  test.setTimeout(300_000);
  for (const phone of [alice, bob]) await restart(phone, nodes);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await goesOverNodes(alice, bob, tag, 120_000);
  const times: number[] = [];
  for (let i = 0; i < 5; i++) {
    times.push(await overNodes(alice, bob, `Public ${tag} ${i}`));
    times.push(await overNodes(bob, alice, `Public back ${tag} ${i}`));
  }
  console.log(`until it was on the other screen, in ms: ${times.join(' ')}`);
});

test('a phone that was away reads what waited on public nodes', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  setOffline(bob, true);
  try {
    forgetLog(alice);
    for (let i = 1; i <= 3; i++) await send(alice, `Waited ${tag} ${i}`);
    await expect.poll(() => log(alice), { timeout: 60_000 }).toContain('sent to nodes');
  } finally {
    setOffline(bob, false);
  }
  for (let i = 1; i <= 3; i++) await expect(text(bob, `Waited ${tag} ${i}`)).toHaveCount(1, { timeout: 90_000 });
});

test('afterwards the chat is back on the servers, and the phones know no public node', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await turn(alice, false);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await talk(alice, bob, `Servers again ${tag}`, 60_000);
  await talk(bob, alice, `Here too ${tag}`, 60_000);
  for (const phone of [alice, bob]) await restart(phone, []);
});
