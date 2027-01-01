import { expect } from './support/phones';
import { talks } from './support/calls';
import { createAccount, fill, openTab, send, text } from './support/haydn';
import { befriend, startOver, test } from './support/three';

startOver();

test('three people can chat in a group', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(240_000);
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
  await expect(text(alice, /^2 (of 7 )?selected$/)).toBeVisible();
  await text(alice, 'Create group').last().tap();
  for (const phone of [bob, carol]) {
    await expect(text(phone, 'Three of us').first()).toBeVisible({ timeout: 90_000 });
    await text(phone, 'Three of us').first().tap();
  }

  const people = [[alice, 'Alice'], [bob, 'Bob'], [carol, 'Carol']] as const;
  for (const [phone, name] of people) {
    await send(phone, `${name} says hello`);
    // Bob and Carol have never met. Their phones first have to connect, through Alice.
    for (const [other] of people) await expect(text(other, `${name} says hello`)).toHaveCount(1, { timeout: 60_000 });
  }
});

test('three people can talk in a group call', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(150_000);
  await alice.screen.getByLabel('Audio call').tap();
  await bob.screen.getByLabel('Answer with audio').tap();
  await carol.screen.getByLabel('Answer with audio').tap();
  for (const phone of [alice, bob, carol]) await talks(phone);

  // One person leaving does not end it for the others.
  await bob.screen.getByLabel('End call').tap();
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
  await new Promise((done) => setTimeout(done, 5_000));
  for (const phone of [alice, carol]) {
    await expect(phone.screen.getByLabel('End call')).toBeVisible();
    await talks(phone);
  }
  await alice.screen.getByLabel('End call').tap();
  // It can end by itself in between.
  if (await carol.screen.getByLabel('End call').isVisible()) await carol.screen.getByLabel('End call').tap({ timeout: 2_000 }).catch(() => {});
  await expect(carol.screen.getByLabel('Attach photo or file')).toBeVisible();
});
