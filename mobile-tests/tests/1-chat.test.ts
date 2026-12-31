import { APP, expect, test } from './support/phones';
import { createAccount, openChat, inviteLink, send, startOver, setOffline, text } from './support/haydn';
import { keepIfSlow } from './support/slow';

// One conversation from first launch onwards. Start from `scripts/two-phones.sh up` or `reset`.
test.describe.configure({ mode: 'serial' });

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));

test('Bob replies to an invite within two minutes', async ({ phones: { alice, bob } }) => {
  // Longer than the limit that it checks.
  test.setTimeout(150_000);
  const started = Date.now();
  await createAccount(alice, 'Alice');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await expect(text(alice, 'Copy link')).toBeVisible();

  await bob.openUrl(await inviteLink(alice));
  // No "Chat with Alice" preview here: the invite's server is only known once Bob's setup adds it.
  // On an emulator that has just started, the first field is selected and the keyboard covers the button.
  await bob.screen.keyboard.hide();
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice, it is Bob' });

  await text(alice, 'Requests (1)').tap();
  await expect(text(alice, 'Hi Alice, it is Bob')).toBeVisible();
  await text(alice, 'Accept').tap();
  await expect(text(alice, 'Only people in this chat can read messages')).toBeVisible();
  await text(bob, 'Alice').tap();
  await expect(text(bob, 'Only people in this chat can read messages')).toBeVisible();

  await send(bob, 'First reply');
  await expect(text(alice, 'First reply')).toBeVisible();
  expect(Date.now() - started).toBeLessThan(120_000);
});

test('messages arrive once and in order, both ways', async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  await send(alice, 'Hello Bob');
  await expect(text(bob, 'Hello Bob')).toBeVisible();
  for (let i = 1; i <= 8; i++) await send(alice, `Burst ${i}`);
  await expect(text(bob, 'Burst 8')).toBeVisible();
  for (let i = 4; i <= 8; i++) await expect(text(bob, `Burst ${i}`)).toHaveCount(1);
  const inOrder = async (from: number, to: number) => {
    const tops: number[] = [];
    for (let i = from; i <= to; i++) tops.push((await text(bob, `Burst ${i}`).boundingBox())!.y);
    expect(tops).toEqual([...tops].sort((a, b) => a - b));
  };
  await inOrder(4, 8);
  // The first ones don't fit on a small screen.
  await bob.screen.keyboard.hide();
  if (!(await text(bob, 'Hello Bob').isVisible())) await bob.screen.swipe('down');
  for (let i = 1; i <= 4; i++) await expect(text(bob, `Burst ${i}`)).toHaveCount(1);
  await inOrder(1, 4);
  await send(bob, 'Got all eight');
  await expect(text(alice, 'Got all eight')).toBeVisible();
});

test('messages written offline are sent after reconnecting', async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  setOffline(alice, true);
  try {
    await send(alice, 'Written offline');
    await expect(text(alice, /Waiting for connection/)).toBeVisible();
    await expect(text(bob, 'Written offline')).not.toBeVisible();
    await send(bob, 'Sent while Alice was away');
  } finally {
    setOffline(alice, false);
  }
  await expect(text(bob, 'Written offline')).toBeVisible({ timeout: 45_000 });
  await expect(text(alice, 'Sent while Alice was away')).toBeVisible({ timeout: 45_000 });
  await expect(text(bob, 'Written offline')).toHaveCount(1);
});

test('the chat survives a restart', async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await bob.terminateApp(APP);
  await send(alice, 'While you were closed');
  const opened = Date.now();
  await bob.launchApp(APP);
  await expect(text(bob, /While you were closed/)).toBeVisible();
  keepIfSlow('after a restart', Date.now() - opened, { alice, bob });
  await text(bob, 'Alice').tap();
  await expect(text(bob, 'Written offline')).toBeVisible();
  await send(bob, 'Back again');
  await expect(text(alice, 'Back again')).toBeVisible();
});
