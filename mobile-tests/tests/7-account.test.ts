import { APP, expect, test, type Phone } from './support/phones';
import { adb, allow, enterPin, field, fill, openTab, send, text } from './support/haydn';
import { restoreFrom } from './support/restore';

// Needs the chat from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts.
// Runs last: it replaces Alice’s phone, which archives her old chats.
test.describe.configure({ mode: 'serial' });

const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const username = `alice_${Date.now().toString(36).slice(-5)}`;
let words = '';
let oldPhone = '';

/** Which phone signed the key that requests to the username are locked with. Nobody can send one if it isn't linked any more. */
async function signedBy() {
  const found = await (await fetch(`${RELAY.split(',')[0].replace('10.0.2.2', '127.0.0.1')}/v1/handles/${username}`)).json();
  return JSON.parse(found.sealed_intro_proof_json).device as string;
}

test('Alice publishes a username and reads her recovery words', async ({ phones: { alice } }) => {
  await openTab(alice, 'You');
  await text(alice, 'Username').first().tap();
  await fill(alice.screen.getByRole('textfield').last(), username);
  await alice.screen.keyboard.hide();
  await text(alice, /^(Publish|Update) username|^Publish/).last().tap();
  await expect(text(alice, new RegExp(`@${username}`)).first()).toBeVisible();
  await expect.poll(() => signedBy().catch(() => '')).not.toBe('');
  oldPhone = await signedBy();

  const row = text(alice, /24 recovery words|Recovery words saved/).first();
  for (let i = 0; i < 5 && !(await row.isVisible()); i++) await alice.screen.swipe('up');
  // A tap misses while the list is still moving.
  const inHaydn = () => adb(alice, 'shell', 'dumpsys window | grep mCurrentFocus').includes('MainActivity');
  await expect.poll(async () => {
    if (!inHaydn() || await text(alice, 'Reveal all').isVisible()) return true;
    await row.tap();
    await new Promise((done) => setTimeout(done, 1_500));
    return false;
  }, { timeout: 20_000 }).toBe(true);
  await enterPin(alice, () => text(alice, 'Reveal all').isVisible());
  await expect.poll(async () => {
    if (await text(alice, 'Hide all').isVisible()) return true;
    await text(alice, 'Reveal all').tap({ timeout: 2_000 }).catch(() => {});
    await new Promise((done) => setTimeout(done, 500));
    return text(alice, 'Hide all').isVisible();
  }, { timeout: 15_000 }).toBe(true);
  const found: Record<string, string> = {};
  for (let i = 0; i < 4 && Object.keys(found).length < 24; i++) {
    if (i > 0) await alice.screen.swipe('up');
    collectWords(await alice.screen.viewTree(), found);
  }
  words = Array.from({ length: 24 }, (_, i) => found[i + 1]).join(' ');
  expect(words.split(' ').filter((w) => w !== 'undefined' && w)).toHaveLength(24);
  // The recovery directory uploads on the next sync, and nothing on screen says when.
  await new Promise((done) => setTimeout(done, 10_000));
});

test('a request sent while the phone is lost survives a restore from 24 words', async ({ phones: { alice, bob } }) => {
  // Without them the account would be gone for good.
  expect(words.split(' ')).toHaveLength(24);
  adb(alice, 'shell', 'pm', 'clear', APP);
  allow(alice);

  await openTab(bob, 'Chats');
  await bob.screen.getByLabel('New chat').tap();
  await text(bob, 'Join').first().tap();
  await fill(field(bob, 0), `@${username}`);
  await bob.screen.keyboard.hide();
  await text(bob, `Send request to @${username}`).tap();
  await expect(bob.screen.getByLabel('New chat')).toBeVisible();

  await restoreFrom(alice, 'Alice', words, RELAY);

  // The old chat goes on by itself, see the next test.
  await expect(text(alice, 'Bob').first()).toBeVisible();
  await expect(text(alice, /Archived · Read only/)).not.toBeVisible();
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, /^Requests/).first().tap();
  await expect(text(alice, 'Accept')).toBeVisible();
  await text(alice, 'Accept').tap();
  await send(alice, 'Back on a new phone');
  await expect.poll(signedBy, { timeout: 60_000 }).not.toBe(oldPhone);
  // Not in the list, where the note about Alice's new name can come after it. Until the new chat is there, the old one is on top.
  await expect.poll(async () => {
    await openTab(bob, 'Chats');
    await text(bob, 'Alice').first().tap();
    await new Promise((done) => setTimeout(done, 1_500));
    return text(bob, 'Back on a new phone').first().isVisible();
  }, { timeout: 60_000 }).toBe(true);
});

test('Bob’s old chat goes on with the new phone', async ({ phones: { bob } }) => {
  test.setTimeout(480_000);
  // It can be above or below the other chat, whichever got something last.
  const line = text(bob, 'Alice set up Haydn on a new phone.').first();
  await expect.poll(async () => {
    for (const chat of [text(bob, 'Alice').first(), text(bob, 'Alice').last()]) {
      await openTab(bob, 'Chats');
      await chat.tap();
      await new Promise((done) => setTimeout(done, 2_000));
      if (await line.isVisible()) return true;
    }
    return false;
  }, { timeout: 300_000 }).toBe(true);
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
});

test('Spaces come back after the restore', async ({ phones: { alice, bob } }) => {
  await openTab(alice, 'Spaces');
  // Other tests can have left more Spaces.
  if (await alice.screen.getByLabel('Show channels or swipe right').isVisible()) await alice.screen.getByLabel('Show channels or swipe right').tap();
  // Otherwise a set without that file looks as if the restore had lost the Space.
  if (await text(alice, 'Welcome to Spaces').isVisible() && await noSpaceBefore(bob)) throw new Error('No Space to come back: run 4-groups-spaces.test.ts before this file');
  await text(alice, /^Club /).first().tap();
  await expect(text(alice, '2 members')).toBeVisible();
  await text(alice, 'general').first().tap();
  // 5-space-owner.test.ts fills the channel, which pushes the first post off the latest page.
  await expect(text(alice, /^(Welcome everyone|Post 55 .*)$/).first()).toBeVisible();
  await openTab(bob, 'Spaces');
  if (await bob.screen.getByLabel('Show channels or swipe right').isVisible()) await bob.screen.getByLabel('Show channels or swipe right').tap();
  await text(bob, /^Club /).first().tap();
  await text(bob, 'general').first().tap();
  await send(alice, 'I am back');
  await expect(text(bob, 'I am back')).toBeVisible();
});

/** Bob keeps his Spaces, so he shows whether there was one. */
async function noSpaceBefore(bob: Phone) {
  await openTab(bob, 'Spaces');
  return text(bob, 'Welcome to Spaces').isVisible();
}

function collectWords(nodes: any[], found: Record<string, string>) {
  for (const node of nodes) {
    const match = /^Word (\d+), (\w+)\. Tap to hide/.exec(node.label ?? '');
    if (match) found[match[1]] = match[2];
    collectWords(node.children ?? [], found);
  }
}
