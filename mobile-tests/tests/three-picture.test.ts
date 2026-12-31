import { expect, type Phone } from './support/phones';
import { createAccount, fill, openChat, openTab, send, text } from './support/haydn';
import { choosePicture, expectPhoto } from './support/picture';
import { befriend, startOver, test } from './support/three';

startOver();

test('in a group only my contacts see my picture, and everybody sees my new name', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(420_000);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  await befriend(alice, carol, 'Carol');

  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), 'Pictures');
  await alice.screen.keyboard.hide();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Carol').last().tap();
  await text(alice, 'Create group').last().tap();
  for (const phone of [bob, carol]) await text(phone, 'Pictures').first().tap();
  await send(bob, 'Before the picture');
  for (const phone of [alice, carol]) await expect(text(phone, 'Before the picture')).toBeVisible({ timeout: 60_000 });
  // It is left of the last message that somebody wrote in a row.
  const beside = (phone: Phone, message: string) => () => text(phone, message).last();
  for (const phone of [alice, carol]) await expectPhoto(phone, beside(phone, 'Before the picture'), false);

  await bob.screen.keyboard.hide();
  await bob.screen.getByLabel('Back to chats').first().tap();
  await choosePicture(bob);
  // Alice has a chat with Bob, which brings it.
  await expectPhoto(alice, beside(alice, 'Before the picture'), true);
  await openTab(bob, 'Chats');
  await openChat(bob, 'Pictures');
  await send(bob, 'After the picture');
  for (const phone of [alice, carol]) await expect(text(phone, 'After the picture')).toBeVisible({ timeout: 60_000 });
  await expectPhoto(alice, beside(alice, 'After the picture'), true);
  // Carol only shares the group with him. By now it would have come to her as well.
  await expectPhoto(carol, beside(carol, 'After the picture'), false);

  // His new name goes to Alice, and she tells the group.
  await bob.screen.keyboard.hide();
  await bob.screen.getByLabel('Back to chats').first().tap();
  await openTab(bob, 'You');
  await text(bob, 'Display name').first().tap();
  await fill(bob.screen.getByRole('textfield').first(), 'Robert');
  await bob.screen.keyboard.hide();
  await text(bob, 'Save name').tap();
  await expect(text(bob, 'Saved')).toBeVisible();
  await openTab(bob, 'Chats');
  await openChat(bob, 'Pictures');
  await send(bob, 'After the name');
  for (const phone of [alice, carol]) {
    await expect(text(phone, 'After the name')).toBeVisible({ timeout: 60_000 });
    await expect(text(phone, 'Bob is now called Robert')).toBeVisible({ timeout: 90_000 });
    // Groups show no names beside the messages.
    await phone.screen.getByLabel('Chat info').tap();
    await text(phone, /^Robert/).first().scrollIntoViewIfNeeded().catch(() => {});
    await expect(text(phone, /^Robert/).first()).toBeVisible({ timeout: 90_000 });
    await phone.screen.getByLabel('Close chat info').tap();
  }
});
