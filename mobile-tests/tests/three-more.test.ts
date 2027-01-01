import { talks } from './support/calls';
import { expect, type Phone } from './support/phones';
import { adb, createAccount, fill, joinSpace, lock, notifications, openActions, openChannel, openChat, openTab, pushFixture, send, setOffline, text, unlock } from './support/haydn';
import { befriend, startOver, test } from './support/three';

startOver();

const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const tag = Date.now().toString(36).slice(-4);

test('three people can react and share files in a group, also after one of them was away', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(400_000);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  await befriend(alice, carol, 'Carol');
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), 'Three of us');
  await alice.screen.keyboard.hide();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Carol').last().tap();
  await text(alice, 'Create group').last().tap();
  for (const phone of [bob, carol]) {
    const began = Date.now();
    await expect(text(phone, 'Three of us').first()).toBeVisible({ timeout: 90_000 });
    console.log(`Three of us visible after ${Date.now() - began} ms`);
    await text(phone, 'Three of us').first().tap();
  }
  for (const [phone, name] of [[alice, 'Alice'], [bob, 'Bob'], [carol, 'Carol']] as const) {
    await send(phone, `${name} is here`);
    for (const other of [alice, bob, carol]) await expect(text(other, `${name} is here`)).toHaveCount(1, { timeout: 60_000 });
  }

  // Bob's message gets a reaction from both others.
  for (const phone of [alice, carol]) { await openActions(phone, 'Bob is here'); await text(phone, '👍').tap(); }
  for (const phone of [alice, bob, carol]) await expect(text(phone, /👍 ?2/)).toBeVisible();

  // Carol is away while the others go on.
  setOffline(carol, true);
  try {
    for (let i = 1; i <= 12; i++) await send(i % 2 ? alice : bob, `Without Carol ${i}`);
    pushFixture(bob, 'notes.txt', `/sdcard/Download/group-${tag}.txt`);
    await bob.screen.keyboard.hide();
    await bob.screen.getByLabel('Attach photo or file').tap();
    await text(bob, 'File').tap();
    await text(bob, `group-${tag}.txt`).first().tap();
    await text(bob, 'Send').last().tap();
    await expect(text(alice, `group-${tag}.txt`).last()).toBeVisible();
  } finally {
    setOffline(carol, false);
  }
  await expect(text(carol, `group-${tag}.txt`).last()).toBeVisible({ timeout: 60_000 });
  for (const i of [12, 11, 10]) await expect(text(carol, `Without Carol ${i}`)).toHaveCount(1);
  await send(carol, 'Back again');
  for (const phone of [alice, bob]) await expect(text(phone, 'Back again')).toBeVisible();
});

test('a third person who calls a locked phone rings once the first call is over', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(200_000);
  await openTab(bob, 'Chats');
  await openTab(alice, 'Chats');
  await openTab(carol, 'Chats');
  await openChat(alice, 'Bob');
  // Carol knows only Alice, so Alice is the one who is called twice.
  await openTab(alice, 'Chats');
  await openChat(bob, 'Alice');
  await openChat(carol, 'Alice');
  for (const phone of [bob, carol]) await phone.screen.keyboard.hide();
  await bob.screen.getByLabel('Audio call').tap();
  await alice.screen.getByLabel('Answer with audio').tap();
  for (const phone of [alice, bob]) await talks(phone);
  lock(alice);
  try {
    await carol.screen.getByLabel('Audio call').tap();
    await new Promise((done) => setTimeout(done, 5_000));
    // No second ringtone, and the first call goes on.
    expect(notifications(alice)).toContain('Call in progress');
    expect(notifications(alice)).not.toMatch(/Incoming/);
    await talks(bob);
    await bob.screen.getByLabel('End call').tap();
    await expect.poll(() => notifications(alice), { timeout: 20_000 }).toMatch(/Incoming/);
    await carol.screen.getByLabel('End call').tap();
    await expect.poll(() => notifications(alice), { timeout: 20_000 }).not.toMatch(/Incoming/);
  } finally {
    await unlock(alice);
  }
});

test('three people share a private vault', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(400_000);
  adb(alice, 'shell', 'am start -n chat.haydn.app/.MainActivity');
  await openTab(alice, 'Spaces');
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), `Trio ${tag}`);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  const [id, code] = [await text(alice, /^sp-[0-9a-f]{32}$/).getText(), await text(alice, /^[0-9a-f]{24}$/).getText()];
  await alice.screen.getByLabel('Close Invite people').tap();
  const link = `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`;
  await joinSpace(bob, `Trio ${tag}`, link);
  await carol.openUrl(link);
  await text(carol, 'Join Space').last().tap();
  await expect(text(carol, '3 members')).toBeVisible();

  await openChannel(alice, 'core-vault');
  await text(alice, 'Activate encrypted vault').first().tap();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Carol').last().tap();
  await text(alice, 'Activate encrypted vault').last().tap();
  await expect(text(alice, 'Private vault · Encrypted')).toBeVisible({ timeout: 60_000 });
  for (const phone of [bob, carol]) {
    await openChannel(phone, 'core-vault');
    await text(phone, 'Use this group').tap({ timeout: 60_000 });
    await expect(text(phone, 'Private vault · Encrypted')).toBeVisible();
  }
  const people: [Phone, string][] = [[alice, 'Alice'], [bob, 'Bob'], [carol, 'Carol']];
  for (const [phone, name] of people) {
    await send(phone, `${name} in the vault`);
    for (const [other] of people) await expect(text(other, `${name} in the vault`)).toHaveCount(1, { timeout: 60_000 });
  }
});
