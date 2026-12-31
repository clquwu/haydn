import { APP, expect, type Phone } from './support/phones';
import { adb, createAccount, fill, openChannel, openChat, openTab, send, tapInSheet, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';
import { befriend, startOver, test } from './support/three';

// Private vaults of a Space are groups with a shared key. Who made one adds and removes people in the group's chat.
startOver();

const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const tag = Date.now().toString(36).slice(-4);
const space = `Safe ${tag}`;
const group = `${space} · #core-vault`;
const sees = (phone: Phone, what: string | RegExp) => expect(text(phone, what).last()).toBeVisible({ timeout: 60_000 });
const seesNot = (phone: Phone, what: string) => expect(text(phone, what)).not.toBeVisible();
const encrypted = (phone: Phone) => expect(text(phone, 'Private vault · Encrypted')).toBeVisible({ timeout: 60_000 });

async function openVault(phone: Phone, name = 'core-vault') {
  await openTab(phone, 'Spaces');
  await openChannel(phone, name);
}

/** Opens the chat of the vault, does something in its details and goes back to the vault. */
async function inGroup(alice: Phone, title: string, change: () => Promise<void>) {
  await openTab(alice, 'Chats');
  await text(alice, title).first().tap();
  await alice.screen.getByLabel('Chat info').tap();
  await change();
  await openVault(alice);
}

async function add(alice: Phone, title: string, name: string) {
  await inGroup(alice, title, async () => {
    await text(alice, 'Add people').tap();
    await text(alice, name).last().tap();
    await text(alice, 'Add', { exact: true }).last().tap();
    await sees(alice, `You added ${name}.`);
  });
}

async function activate(alice: Phone, ...names: string[]) {
  await text(alice, 'Activate encrypted vault').first().tap();
  for (const name of names) await text(alice, name).last().tap();
  await text(alice, 'Activate encrypted vault').last().tap();
  await encrypted(alice);
}

async function accept(phone: Phone, name = 'core-vault') {
  await openVault(phone, name);
  await text(phone, 'Use this group').tap({ timeout: 90_000 });
  await encrypted(phone);
}

test('two of three people in a Space share a vault, and the third sees nothing of it', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(400_000);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  await befriend(alice, carol, 'Carol');
  await openTab(alice, 'Spaces');
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), space);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  const [id, code] = [await text(alice, /^sp-[0-9a-f]{32}$/).getText(), await text(alice, /^[0-9a-f]{24}$/).getText()];
  await alice.screen.getByLabel('Close Invite people').tap();
  for (const phone of [bob, carol]) {
    await phone.openUrl(`haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`);
    await text(phone, 'Join Space').last().tap();
    await expect(text(phone, 'Join Space')).not.toBeVisible();
  }
  await openChannel(alice, 'core-vault');
  await activate(alice, 'Bob');
  await accept(bob);
  await send(alice, `Before Carol ${tag}`);
  await sees(bob, `Before Carol ${tag}`);
  await send(bob, `Bob reads ${tag}`);
  await sees(alice, `Bob reads ${tag}`);
  await openVault(carol);
  await sees(carol, 'Ask the owner to activate this private vault.');
});

test('a new name for the group changes nothing in the vault', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await inGroup(alice, group, async () => {
    await text(alice, 'Rename group').tap();
    await fill(alice.screen.getByRole('textfield').first(), `Crew ${tag}`);
    await alice.screen.keyboard.hide();
    await text(alice, 'Save').last().tap();
    await sees(alice, `You named the group “Crew ${tag}”.`);
  });
  await sees(bob, `The group is now called “Crew ${tag}”.`);
  // It is a line of its own, not a message of somebody.
  await expect(text(bob, 'Member')).not.toBeVisible();
  await send(alice, `After the name ${tag}`);
  await sees(bob, `After the name ${tag}`);
});

test('somebody who joins later finds the vault and reads what is written from then on', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(240_000);
  await add(alice, `Crew ${tag}`, 'Carol');
  await accept(carol);
  await sees(bob, 'Carol was added.');
  await send(alice, `Hello Carol ${tag}`);
  for (const phone of [bob, carol]) await sees(phone, `Hello Carol ${tag}`);
  await seesNot(carol, `Before Carol ${tag}`);
  await seesNot(carol, `After the name ${tag}`);
  await send(carol, `Carol here ${tag}`);
  await send(bob, `Bob here ${tag}`);
  for (const phone of [alice, bob]) await sees(phone, `Carol here ${tag}`);
  for (const phone of [alice, carol]) await sees(phone, `Bob here ${tag}`);
});

test('somebody who is removed keeps what they had, gets nothing more, and can come back', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(300_000);
  await inGroup(alice, `Crew ${tag}`, async () => {
    await alice.screen.getByLabel('Remove Bob').tap();
    await text(alice, 'Remove', { exact: true }).last().tap();
    await expect(alice.screen.getByLabel('Remove Bob')).not.toBeVisible();
    await alice.screen.getByLabel('Close chat info').tap();
  });
  await sees(bob, 'You are no longer in this group.');
  await sees(carol, 'Bob is no longer in this group.');
  await expect(bob.screen.getByLabel('Record a voice note')).not.toBeVisible();
  await send(alice, `Without Bob ${tag}`);
  await sees(carol, `Without Bob ${tag}`);
  await send(carol, `Carol without Bob ${tag}`);
  await sees(alice, `Carol without Bob ${tag}`);
  await sees(bob, `Hello Carol ${tag}`);
  await seesNot(bob, `Without Bob ${tag}`);
  // Also not after a new start.
  adb(bob, 'shell', `am force-stop ${APP}`);
  adb(bob, 'shell', `am start -n ${APP}/.MainActivity`);
  await openVault(bob);
  await sees(bob, 'You are no longer in this group.');
  await seesNot(bob, `Without Bob ${tag}`);
  await add(alice, `Crew ${tag}`, 'Bob');
  await send(alice, `Bob is back ${tag}`);
  await sees(bob, `Bob is back ${tag}`);
  await seesNot(bob, `Without Bob ${tag}`);
  await send(bob, `Thanks ${tag}`);
  for (const phone of [alice, carol]) await sees(phone, `Thanks ${tag}`);
});

test('a vault for 250 people is offered in one line and works', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(300_000);
  // A test build adds people who don't exist.
  adb(alice, 'shell', `run-as ${APP} sh -c 'echo 247 > files/group-extra'`);
  try {
    const channels = alice.screen.getByLabel('Show channels or swipe right');
    if (await channels.isVisible()) await channels.tap();
    await alice.screen.getByLabel('Create channel').tap();
    await fill(alice.screen.getByRole('textfield').first(), `large-${tag}`);
    await alice.screen.keyboard.hide();
    await tapInSheet(alice, text(alice, 'Private vault').last());
    await tapInSheet(alice, text(alice, 'Create Channel').last());
    await openChannel(alice, `large-${tag}`);
    await activate(alice, 'Bob', 'Carol');
  } finally {
    adb(alice, 'shell', `run-as ${APP} rm files/group-extra`);
  }
  await openVault(carol, `large-${tag}`);
  await sees(carol, /and 245 more\.$/);
  for (const phone of [bob, carol]) await accept(phone, `large-${tag}`);
  await send(alice, `To 250 ${tag}`);
  for (const phone of [bob, carol]) await sees(phone, `To 250 ${tag}`);
  await send(carol, `One of 250 ${tag}`);
  for (const phone of [alice, bob]) await sees(phone, `One of 250 ${tag}`);
});

// Last, because Bob gets a new phone.
test('somebody with a new phone comes back into the vault by themselves', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(900_000);
  await openVault(alice);
  await openVault(carol);
  const words = await readWords(bob);
  // The list of chats and Spaces is saved up to 50 s after a change, and nothing on screen says when.
  await new Promise((done) => setTimeout(done, 75_000));
  emptyPhone(bob);
  await restoreFrom(bob, 'Bob', words, RELAY);
  await sees(alice, /^Bob has a new phone and is in again once your chat with them is set up there/);

  // Once the chat between the two goes on, the maker's phone sends the new key by itself.
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await expect(text(bob, 'You set up Haydn on a new phone.')).toBeVisible({ timeout: 300_000 });
  await openVault(bob);
  // It is asked for again only if the vault wasn't in the backup.
  const use = text(bob, 'Use this group');
  await expect(use.or(text(bob, 'Private vault · Encrypted')).first()).toBeVisible({ timeout: 120_000 });
  if (await use.isVisible()) await use.tap();
  await encrypted(bob);
  await send(alice, `Welcome back ${tag}`);
  for (const phone of [bob, carol]) await sees(phone, `Welcome back ${tag}`);
  await send(bob, `From the new phone ${tag}`);
  for (const phone of [alice, carol]) await sees(phone, `From the new phone ${tag}`);
});
