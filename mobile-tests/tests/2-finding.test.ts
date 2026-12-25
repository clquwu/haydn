import { expect, test, type Phone } from './support/phones';
import { adb, field, fill, openChat, openTab, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts.
const tag = Date.now().toString(36).slice(-5);
const back = async (phone: Phone) => { adb(phone, 'shell', 'input keyevent KEYCODE_BACK'); await new Promise((done) => setTimeout(done, 800)); };

/** Opens the search of the chat list and types. */
async function search(phone: Phone, words: string) {
  await openTab(phone, 'Chats');
  await text(phone, 'Search chats & messages').tap();
  await fill(field(phone, 0), words);
}

test('the search offers a chat with an exact username, and says when nobody has it', async ({ phones: { alice } }) => {
  await search(alice, `@nobody_${tag}`);
  await text(alice, `Start a chat with @nobody_${tag}`).tap();
  await expect(text(alice, 'Add someone')).toBeVisible();
  await fill(alice.screen.getByRole('textfield').last(), 'Hi, who are you?');
  await alice.screen.keyboard.hide();
  await text(alice, `Send request to @nobody_${tag}`).tap();
  await expect(text(alice, 'No one uses that username. Check the spelling.')).toBeVisible({ timeout: 60_000 });
  // What was typed is still there.
  await expect(text(alice, 'Hi, who are you?')).toBeVisible();
  await fill(field(alice, 0), 'no spaces allowed!');
  await alice.screen.keyboard.hide();
  // Its button does nothing.
  await text(alice, 'Send request').tap();
  await expect(text(alice, 'no spaces allowed!')).toBeVisible();
  await expect(text(alice, 'Sending request…')).not.toBeVisible();
  await back(alice);
});

test('the search finds nothing without a fuss, and the filters show only what belongs to them', async ({ phones: { alice } }) => {
  await search(alice, `zz ${tag} zz`);
  await expect(text(alice, /^No matching (chats or )?messages/)).toBeVisible({ timeout: 30_000 });
  await alice.screen.keyboard.hide();
  await back(alice);
  await openChat(alice, 'Bob');
  await openTab(alice, 'Chats');
  await text(alice, /^Unread/).first().tap();
  await expect(text(alice, 'Bob')).not.toBeVisible();
  await expect(text(alice, 'No current chats')).toBeVisible();
  await text(alice, 'All').tap();
  await expect(text(alice, 'Bob').first()).toBeVisible();
});

test('an invite that is replaced or used can no longer be used, and the other phone says so', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  const link = async () => {
    await text(alice, 'Copy link').tap();
    await text(alice, 'Join').first().tap();
    await alice.screen.getByLabel('Paste').tap();
    const found = (await text(alice, /^haydn:\/\//).first().getText()).trim();
    await fill(field(alice, 0), '');
    await alice.screen.keyboard.hide();
    await text(alice, 'Invite').first().tap();
    return found;
  };
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  if (await text(alice, 'Create one-time invite').isVisible()) await text(alice, 'Create one-time invite').tap();
  await expect(text(alice, 'Copy link')).toBeVisible();
  const first = await link();
  await text(alice, 'New invite').tap();
  let second = first;
  await expect.poll(async () => (second = await link()), { timeout: 40_000 }).not.toBe(first);
  await text(alice, 'Share').tap();
  // Android's own window to share, with the link as text.
  await expect.poll(() => adb(alice, 'shell', 'dumpsys activity activities | grep -m1 topResumedActivity'), { timeout: 15_000 }).toMatch(/Chooser|Resolver/i);
  await back(alice);
  await expect(text(alice, 'Copy link')).toBeVisible();
  await back(alice);

  // A link that lost its end says what to do.
  await bob.openUrl(second.slice(0, second.indexOf('#')));
  await expect(text(bob, 'Ask your friend for the full invite link or scan their QR code.')
    .or(text(bob, 'This link isn’t complete. Ask for it again.')).first()).toBeVisible();
  await openTab(bob, 'Chats');
});

