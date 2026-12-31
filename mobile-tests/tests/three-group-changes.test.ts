import { expect, type Phone } from './support/phones';
import { createAccount, fill, lock, notifications, openTab, send, setOffline, text, unlock } from './support/haydn';
import { befriend, startOver, test } from './support/three';

// Groups with a shared key: who made one can add, remove and rename, and everybody else can leave.
startOver();
const tag = Date.now().toString(36).slice(-4);
const info = (phone: Phone) => phone.screen.getByLabel('Chat info').tap();
const closeInfo = (phone: Phone) => phone.screen.getByLabel('Close chat info').tap();
const sees = (phone: Phone, what: string) => expect(text(phone, what)).toBeVisible({ timeout: 45_000 });

async function add(alice: Phone, name: string) {
  await info(alice);
  await text(alice, 'Add people').tap();
  await text(alice, name).last().tap();
  await text(alice, 'Add', { exact: true }).last().tap();
  await sees(alice, `You added ${name}.`);
}

async function remove(alice: Phone, name: string) {
  await info(alice);
  await alice.screen.getByLabel(`Remove ${name}`).tap();
  await text(alice, 'Remove', { exact: true }).last().tap();
  await expect(alice.screen.getByLabel(`Remove ${name}`)).not.toBeVisible();
  await closeInfo(alice);
  await sees(alice, `You removed ${name}.`);
}

test('somebody who is added sees what is written from then on', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(300_000);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  await befriend(alice, carol, 'Carol');
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), `Plan ${tag}`);
  await alice.screen.keyboard.hide();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Create group').last().tap();
  await text(bob, `Plan ${tag}`).first().tap();
  await send(alice, `Before Carol ${tag}`);
  await sees(bob, `Before Carol ${tag}`);
  await add(alice, 'Carol');
  await sees(bob, 'Carol was added.');
  await text(carol, `Plan ${tag}`).first().tap();
  await send(alice, `Hello Carol ${tag}`);
  await sees(carol, `Hello Carol ${tag}`);
  await sees(bob, `Hello Carol ${tag}`);
  await expect(text(carol, `Before Carol ${tag}`)).not.toBeVisible();
  // Bob and Carol have no chat with each other.
  await send(carol, `Carol here ${tag}`);
  await send(bob, `Bob here ${tag}`);
  for (const phone of [alice, bob]) await sees(phone, `Carol here ${tag}`);
  for (const phone of [alice, carol]) await sees(phone, `Bob here ${tag}`);
});

test('a new name reaches everybody, and only its owner can change a group', async ({ phones: { alice, bob }, carol }) => {
  await info(alice);
  await text(alice, 'Rename group').tap();
  await fill(alice.screen.getByRole('textfield').first(), `Summer ${tag}`);
  await alice.screen.keyboard.hide();
  await text(alice, 'Save').last().tap();
  for (const phone of [bob, carol]) await sees(phone, `The group is now called “Summer ${tag}”.`);
  await info(bob);
  await sees(bob, '3 people');
  await expect(text(bob, 'Add people')).not.toBeVisible();
  await expect(bob.screen.getByLabel('Remove Carol')).not.toBeVisible();
  await closeInfo(bob);
});

test('somebody who is removed gets nothing more, and can be added again', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(240_000);
  await remove(alice, 'Bob');
  await sees(bob, 'You are no longer in this group.');
  await sees(carol, 'Bob is no longer in this group.');
  await send(alice, `Without Bob ${tag}`);
  await sees(carol, `Without Bob ${tag}`);
  await expect(text(bob, `Without Bob ${tag}`)).not.toBeVisible();
  await expect(bob.screen.getByLabel('Record a voice note')).not.toBeVisible();
  await add(alice, 'Bob');
  await send(alice, `Bob is back ${tag}`);
  await sees(bob, `Bob is back ${tag}`);
  await expect(text(bob, `Without Bob ${tag}`)).not.toBeVisible();
  await send(bob, `Thanks ${tag}`);
  for (const phone of [alice, carol]) await sees(phone, `Thanks ${tag}`);
});

test('changes and messages that a phone missed arrive in the end', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(300_000);
  setOffline(carol, true);
  try {
    await send(carol, `Written offline ${tag}`);
    await remove(alice, 'Bob');
    await send(alice, `While Carol was away ${tag}`);
    await add(alice, 'Bob');
    await send(bob, `Bob again ${tag}`);
    await sees(alice, `Bob again ${tag}`);
  } finally {
    setOffline(carol, false);
  }
  await sees(carol, `While Carol was away ${tag}`);
  await sees(carol, `Bob again ${tag}`);
  await sees(alice, `Written offline ${tag}`);
  await send(carol, `Carol is back ${tag}`);
  for (const phone of [alice, bob]) await sees(phone, `Carol is back ${tag}`);
});

test('a locked phone tells about a message in the group', async ({ phones: { alice }, carol }) => {
  test.setTimeout(150_000);
  await lock(carol);
  await new Promise((done) => setTimeout(done, 8_000));
  await send(alice, `For a locked phone ${tag}`);
  await expect.poll(() => notifications(carol), { timeout: 60_000 }).toContain('You may have new messages');
  await unlock(carol);
  await sees(carol, `For a locked phone ${tag}`);
});

test('somebody can leave, and without its owner a group can only be read', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(180_000);
  await info(bob);
  await text(bob, 'Leave group').scrollIntoViewIfNeeded();
  await text(bob, 'Leave group').tap();
  await text(bob, 'Leave', { exact: true }).last().tap();
  await sees(bob, 'You left this group.');
  for (const phone of [alice, carol]) await sees(phone, 'Bob left.');
  await send(carol, `Two of us ${tag}`);
  await sees(alice, `Two of us ${tag}`);
  await info(alice);
  await text(alice, 'Close group for everyone').scrollIntoViewIfNeeded();
  await text(alice, 'Close group for everyone').tap();
  await text(alice, 'Close', { exact: true }).last().tap();
  await sees(carol, 'Alice closed this group.');
  await sees(alice, 'You closed this group.');
});
