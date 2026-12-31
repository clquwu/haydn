import { APP, expect, test, type Phone } from './support/phones';
import { fill, openChat, openTab, send, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts, and no other groups that Alice made. Takes about ten minutes.
const tag = Date.now().toString(36).slice(-4);
const MOST = 20;
const name = (n: number) => `Row${n} ${tag}`;

async function makeGroup(alice: Phone, title: string) {
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), title);
  await alice.screen.keyboard.hide();
  await text(alice, 'Bob').last().tap();
  await expect(text(alice, /^1 (of \d+ )?selected$/)).toBeVisible();
  await text(alice, 'Create group').last().tap();
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 60_000 });
}

test('the 21st group from somebody waits until one of the others is answered', async ({ phones: { alice, bob } }) => {
  test.setTimeout(1_500_000);
  for (const phone of [alice, bob]) await phone.launchApp(APP);
  await openTab(bob, 'Chats');
  for (let n = 1; n <= MOST; n++) {
    await makeGroup(alice, name(n));
    await expect(text(bob, name(n)).first()).toBeVisible({ timeout: 90_000 });
  }

  await makeGroup(alice, name(MOST + 1));
  await openChat(bob, 'Alice');
  await expect(text(bob, new RegExp(`^Alice added you to the group “${name(MOST + 1)}”`))).toBeVisible({ timeout: 90_000 });
  await openTab(bob, 'Chats');
  await expect(text(bob, name(MOST)).first()).toBeVisible();
  await expect(text(bob, name(MOST + 1))).not.toBeVisible();

  await text(bob, name(MOST)).first().tap();
  await send(bob, `Hello there ${tag}`);
  await openTab(bob, 'Chats');
  await expect(text(bob, name(MOST + 1)).first()).toBeVisible({ timeout: 90_000 });
  await openChat(bob, name(MOST + 1));
  await send(bob, `Here at last ${tag}`);
  await expect(text(alice, `Here at last ${tag}`)).toBeVisible({ timeout: 60_000 });
});
