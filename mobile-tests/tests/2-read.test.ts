import { expect, test, type Phone } from './support/phones';
import { adb, openChat, openTab, send, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
/** What is said below the newest message that this phone sent. */
const receipt = (phone: Phone, kind: 'Sent' | 'Read') => text(phone, new RegExp(`^${kind} (· )?\\d`)).last();

async function toggleReceipts(phone: Phone) {
  await openTab(phone, 'You');
  const row = text(phone, 'Read receipts').first();
  for (let i = 0; i < 6 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  await row.tap();
  await wait(1);
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
}

test('a message counts as read once the other person has it on the screen', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await openTab(bob, 'Chats');
  await openChat(alice, 'Bob');
  await send(alice, `Seen yet ${tag}`);
  await expect(text(bob, new RegExp(`Seen yet ${tag}`))).toBeVisible();
  await expect(receipt(alice, 'Sent')).toBeVisible();
  // It is in Bob's list of chats, but he hasn't opened it.
  await wait(6);
  await expect(receipt(alice, 'Read')).not.toBeVisible();
  await openChat(bob, 'Alice');
  await expect(receipt(alice, 'Read')).toBeVisible();
  // Also for one that comes while the chat is open.
  await send(alice, `And this ${tag}`);
  await expect(text(bob, `And this ${tag}`)).toBeVisible();
  await expect(receipt(alice, 'Read')).toBeVisible();
  await expect(receipt(alice, 'Sent')).not.toBeVisible();
  await send(bob, `Yes ${tag}`);
  await expect(receipt(bob, 'Read')).toBeVisible();
});

test('without read receipts neither of the two sees them', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(bob, 'Chats');
  await toggleReceipts(bob);
  try {
    await openChat(bob, 'Alice');
    await openChat(alice, 'Bob');
    await send(alice, `Not told ${tag}`);
    await expect(text(bob, `Not told ${tag}`)).toBeVisible();
    await send(bob, `Nor me ${tag}`);
    await expect(text(alice, `Nor me ${tag}`)).toBeVisible();
    await wait(8);
    for (const phone of [alice, bob]) await expect(receipt(phone, 'Read')).not.toBeVisible();
  } finally {
    await toggleReceipts(bob);
  }
  await openChat(bob, 'Alice');
  await send(alice, `Told again ${tag}`);
  await expect(receipt(alice, 'Read')).toBeVisible();
});
