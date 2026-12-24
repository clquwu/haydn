import { APP, expect, test, type Phone } from './support/phones';
import { adb, enterPin, field, fill, openTab, send, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts.
// Runs last: it replaces Alice’s phone, which archives her old chats.
test.describe.configure({ mode: 'serial' });

const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const username = `alice_${Date.now().toString(36).slice(-5)}`;
let words = '';
let oldPhone = '';

/** Which phone signed the key that requests to the username are locked with. Nobody can send one if it isn't linked any more. */
async function signedBy() {
  const found = await (await fetch(`${RELAY.replace('10.0.2.2', '127.0.0.1')}/v1/handles/${username}`)).json();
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
  await text(alice, 'Reveal all').tap();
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
  for (const p of ['POST_NOTIFICATIONS', 'RECORD_AUDIO', 'CAMERA']) {
    adb(alice, 'shell', 'pm', 'grant', APP, `android.permission.${p}`);
  }

  await openTab(bob, 'Chats');
  await bob.screen.getByLabel('New chat').tap();
  await text(bob, 'Join').first().tap();
  await fill(field(bob, 0), `@${username}`);
  await bob.screen.keyboard.hide();
  await text(bob, `Send request to @${username}`).tap();
  await expect(bob.screen.getByLabel('New chat')).toBeVisible();

  await alice.launchApp(APP);
  await fill(field(alice, 0), 'Alice');
  await alice.screen.keyboard.hide();
  await text(alice, 'Restore with 24 words or a backup file').tap();
  await fill(field(alice, 1), words);
  await alice.screen.keyboard.hide();
  await text(alice, 'Advanced network settings').scrollIntoViewIfNeeded();
  await text(alice, 'Advanced network settings').tap();
  await alice.screen.getByRole('textfield').last().scrollIntoViewIfNeeded();
  await fill(alice.screen.getByRole('textfield').last(), RELAY);
  await alice.screen.keyboard.hide();
  await text(alice, 'Restore Haydn account').scrollIntoViewIfNeeded();
  await text(alice, 'Restore Haydn account').tap();
  await enterPin(alice, () => alice.screen.getByLabel('New chat').isVisible());

  // Old chats come back as history only. Haydn never recreates a chat silently.
  await expect(text(alice, /Archived · Read only/).first()).toBeVisible();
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

test('Bob’s old chat pauses once the lost phone is removed', async ({ phones: { bob } }) => {
  await openTab(bob, 'Chats');
  await text(bob, 'Alice').last().tap(); // Below the new chat, which is newer.
  await expect(text(bob, 'Device changed. Sending paused')).toBeVisible();
  await expect(bob.screen.getByLabel('Attach photo or file')).not.toBeVisible();
});

test('Spaces come back after the restore', async ({ phones: { alice, bob } }) => {
  await openTab(alice, 'Spaces');
  // Other tests can have left more Spaces.
  if (await alice.screen.getByLabel('Show channels or swipe right').isVisible()) await alice.screen.getByLabel('Show channels or swipe right').tap();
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

function collectWords(nodes: any[], found: Record<string, string>) {
  for (const node of nodes) {
    const match = /^Word (\d+), (\w+)\. Tap to hide/.exec(node.label ?? '');
    if (match) found[match[1]] = match[2];
    collectWords(node.children ?? [], found);
  }
}
