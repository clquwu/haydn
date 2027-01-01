import { execFileSync } from 'node:child_process';
import { join } from 'node:path';
import { APP, expect, type Phone } from './support/phones';
import { adb, createAccount, fill, inviteLink, notifications, openChat, openTab, pushFixture, RELAY, send, sendNewestPhoto, setOffline, tapInSheet, text } from './support/haydn';
import { backUp, emptyPhone, readWords, restoreFrom } from './support/restore';
import { befriend, startOver, test } from './support/three';

/*
 * Alice deletes her chat with Bob for good and keeps the one with Carol. It must not come back: not after a start, in the search,
 * with a message that Bob writes, or with a restore. The phone does soon what it otherwise does within hours (files/records-soon).
 */
startOver();
const tag = Date.now().toString(36).slice(-4);
const club = `Club ${tag}`;
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const relays = RELAY.includes('8791') ? ['relay', 'relay2'] : ['relay'];
/** How many accounts each server was told to delete. Every chat has one of its own. */
const deletedThere = () => relays.map((name) => Number(execFileSync('sqlite3', ['-readonly', join(__dirname, `../.run/${name}-data/haydn_relay_meta.sqlite`),
  'SELECT COUNT(*) FROM deleted_accounts'], { encoding: 'utf8' })));

async function askToDelete(phone: Phone, button: string, title: string) {
  await phone.screen.keyboard.hide();
  await phone.screen.getByLabel('Chat info').tap();
  await tapInSheet(phone, text(phone, button));
  await expect(text(phone, title)).toBeVisible();
  if (button === 'Delete chat') await expect(text(phone, /What you sent already can still arrive, so the servers keep it for up to 14 days\./)).toBeVisible();
}
async function chatAgain(alice: Phone, bob: Phone) {
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  const link = await inviteLink(alice);
  await openTab(bob, 'Chats');
  await bob.openUrl(link);
  await text(bob, /^Send (private )?request$/).tap({ timeout: 30_000 });
  await text(alice, /^(Requests \(1\)|1 contact request)$/).first().tap({ timeout: 60_000 });
  await text(alice, 'Accept').tap();
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 60_000 });
}
/** Rows of the chat list. The one of a group has all its names. */
const row = (phone: Phone, name: string) => text(phone, name);

test('a deleted chat is gone from the phone and the search', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(480_000);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  await befriend(alice, carol, 'Carol');
  await openChat(bob, 'Alice');
  await openChat(carol, 'Alice');
  await openTab(alice, 'Chats');
  await openChat(alice, 'Carol');
  await send(alice, `For Carol ${tag}`);
  await expect(text(carol, `For Carol ${tag}`)).toBeVisible({ timeout: 45_000 });
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await send(alice, `Secret ${tag}`);
  await send(bob, `Answer ${tag}`);
  await expect(text(alice, `Answer ${tag}`)).toBeVisible({ timeout: 45_000 });
  pushFixture(alice, 'photo.png', `/sdcard/Pictures/gone-${tag}.png`);
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Attach photo or file').tap();
  await text(alice, 'Photo').tap();
  await sendNewestPhoto(alice);
  await expect(bob.screen.getByLabel('Photo', { exact: true }).last()).toBeVisible({ timeout: 45_000 });
  await alice.screen.keyboard.hide();
  await backUp(alice);
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');

  const before = deletedThere();
  await askToDelete(alice, 'Delete chat', 'Delete the chat with Bob?');
  await text(alice, 'Cancel').tap();
  await expect(text(alice, 'Delete the chat with Bob?')).not.toBeVisible();
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(text(alice, `Secret ${tag}`)).toBeVisible();
  await askToDelete(alice, 'Delete chat', 'Delete the chat with Bob?');
  await text(alice, 'Delete', { exact: true }).last().tap();
  await expect(alice.screen.getByLabel('New chat')).toBeVisible();
  await expect(row(alice, 'Bob')).toHaveCount(0);
  await expect(row(alice, 'Carol').first()).toBeVisible();

  await alice.terminateApp(APP);
  await alice.launchApp(APP);
  await openTab(alice, 'Chats');
  await expect(row(alice, 'Carol').first()).toBeVisible();
  await expect(row(alice, 'Bob')).toHaveCount(0);
  await text(alice, 'Search chats & messages').tap();
  await fill(alice.screen.getByRole('textfield').last(), `Secret ${tag}`);
  await wait(5);
  // Only what was typed.
  await expect(text(alice, new RegExp(`Secret ${tag}`))).toHaveCount(1);
  // The photo keeps the chat's account there for 7 days.
  console.log(`DELETE CHAT accounts deleted on the servers: ${before} before, ${deletedThere()} after`);
});

test('what the other one writes doesn’t bring it back', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await alice.terminateApp(APP);
  await alice.launchApp(APP);
  await openTab(alice, 'Chats');
  await send(bob, `Are you there ${tag}`);
  await wait(45);
  await expect(row(alice, 'Bob')).toHaveCount(0);
  expect(notifications(alice)).not.toMatch(/Bob|new message/);
  // Bob isn't told, and keeps what he has.
  for (const words of ['Secret', 'Answer', 'Are you there']) await expect(text(bob, `${words} ${tag}`)).toBeVisible();
  await expect(text(bob, /deleted/i)).toHaveCount(0);
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
});

test('a restore brings back the other chat, but not this one', async ({ phones: { alice }, carol }) => {
  test.setTimeout(600_000);
  await backUp(alice);
  // The contact list is saved up to 50 s after a change.
  await wait(75);
  const words = await readWords(alice);
  emptyPhone(alice);
  await restoreFrom(alice, 'Alice', words, RELAY);
  await openTab(alice, 'Chats');
  await expect(row(alice, 'Carol').first()).toBeVisible({ timeout: 90_000 });
  await row(alice, 'Carol').first().tap();
  await expect(text(alice, `For Carol ${tag}`)).toBeVisible({ timeout: 90_000 });
  await openTab(alice, 'Chats');
  // Old messages come in for a while after a restore.
  await wait(45);
  await expect(row(alice, 'Bob')).toHaveCount(0);
  await expect(text(carol, `For Carol ${tag}`)).toBeVisible();
});

test('the two can start again', async ({ phones: { alice, bob } }) => {
  test.setTimeout(600_000);
  await chatAgain(alice, bob);
  await send(alice, `Again ${tag}`);
  await expect.poll(async () => {
    await openTab(bob, 'Chats');
    await row(bob, 'Alice').first().tap();
    return expect(text(bob, `Again ${tag}`)).toBeVisible({ timeout: 8_000 }).then(() => true, () => false);
  }, { timeout: 90_000 }).toBe(true);
  await send(bob, `Good ${tag}`);
  await expect(text(alice, `Good ${tag}`)).toBeVisible({ timeout: 60_000 });
  await expect(text(alice, `Secret ${tag}`)).toHaveCount(0);

  // Without files, and with everything read, no server has to keep anything for Bob. So the chat's account goes there too.
  await send(alice, `Read this ${tag}`);
  await expect(text(bob, `Read this ${tag}`)).toBeVisible({ timeout: 60_000 });
  await alice.screen.keyboard.hide();
  await expect(text(alice, /^Read (· )?\d/).last()).toBeVisible({ timeout: 45_000 });
  const before = deletedThere();
  await askToDelete(alice, 'Delete chat', 'Delete the chat with Bob?');
  await text(alice, 'Delete', { exact: true }).last().tap();
  await expect(alice.screen.getByLabel('New chat')).toBeVisible();
  await expect.poll(() => deletedThere().every((count, i) => count > before[i]), { timeout: 240_000, intervals: [5_000] }).toBe(true);
  console.log(`DELETE CHAT read and without files: ${before} accounts deleted before, ${deletedThere()} after`);
});

test('what was sent right before still arrives, also at a phone that was off', async ({ phones: { alice, bob } }) => {
  test.setTimeout(480_000);
  await chatAgain(alice, bob);
  // Until the chat is set up, everything only waits on Alice's phone.
  await send(alice, `Ready ${tag}`);
  await expect.poll(async () => {
    await openTab(bob, 'Chats');
    await row(bob, 'Alice').first().tap();
    return expect(text(bob, `Ready ${tag}`)).toBeVisible({ timeout: 8_000 }).then(() => true, () => false);
  }, { timeout: 90_000 }).toBe(true);
  await openTab(bob, 'Chats');
  setOffline(bob, true);
  const before = deletedThere();
  try {
    pushFixture(alice, 'photo.png', `/sdcard/Pictures/last-${tag}.png`);
    await send(alice, `Last words ${tag}`);
    await alice.screen.keyboard.hide();
    await alice.screen.getByLabel('Attach photo or file').tap();
    await text(alice, 'Photo').tap();
    await sendNewestPhoto(alice);
    await askToDelete(alice, 'Delete chat', 'Delete the chat with Bob?');
    await text(alice, 'Delete', { exact: true }).last().tap();
    await expect(alice.screen.getByLabel('New chat')).toBeVisible();
    await expect(row(alice, 'Bob')).toHaveCount(0);
    await wait(120);
    // If the chat's account were gone by now, the servers would have thrown away what Bob hasn't fetched yet.
    console.log(`DELETE CHAT unread: ${before} accounts deleted before, ${deletedThere()} after`);
    expect(deletedThere()).toEqual(before);
  } finally {
    setOffline(bob, false);
  }
  await row(bob, 'Alice').first().tap();
  await expect(text(bob, `Last words ${tag}`)).toBeVisible({ timeout: 90_000 });
  const photo = bob.screen.getByLabel('Photo', { exact: true }).last();
  await expect(photo).toBeVisible({ timeout: 90_000 });
  await photo.tap();
  await expect(bob.screen.getByLabel('Attach photo or file')).not.toBeVisible();
  adb(bob, 'shell', 'input keyevent KEYCODE_BACK');
  await send(bob, `Thanks ${tag}`);
  await wait(30);
  await expect(row(alice, 'Bob')).toHaveCount(0);
});

test('somebody deletes a group and leaves it with that, and its maker closes it', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(420_000);
  // They need a chat for it, and Alice has just deleted hers. Bob makes the group, because Alice's chat with Carol is an old one.
  await chatAgain(alice, bob);
  // Until the new chat finishes setting up, the picker could still offer an older one that Alice deleted.
  await send(alice, `Ready2 ${tag}`);
  await expect.poll(async () => {
    await openTab(bob, 'Chats');
    await row(bob, 'Alice').first().tap();
    return expect(text(bob, `Ready2 ${tag}`)).toBeVisible({ timeout: 8_000 }).then(() => true, () => false);
  }, { timeout: 90_000 }).toBe(true);
  await openTab(bob, 'Chats');
  await bob.screen.getByLabel('New chat').tap();
  await text(bob, 'New group').first().tap();
  await fill(bob.screen.getByRole('textfield').first(), club);
  await bob.screen.keyboard.hide();
  await text(bob, 'Alice').last().tap();
  await text(bob, 'Create group').last().tap();
  await openTab(alice, 'Chats');
  await row(alice, club).first().tap({ timeout: 90_000 });
  await send(alice, `Here ${tag}`);
  await expect(text(bob, `Here ${tag}`)).toBeVisible({ timeout: 60_000 });

  // Without a connection nobody would hear of it, so nothing happens.
  adb(alice, 'shell', 'cmd connectivity airplane-mode enable');
  try {
    await askToDelete(alice, 'Delete group', `Delete ${club}?`);
    await text(alice, 'Delete', { exact: true }).last().tap();
    await expect(text(alice, /^Haydn couldn’t leave the group, so nothing was deleted\./)).toBeVisible({ timeout: 90_000 });
  } finally {
    adb(alice, 'shell', 'cmd connectivity airplane-mode disable');
  }
  await wait(15);
  await openTab(alice, 'Chats');
  await row(alice, club).first().tap();
  await send(alice, `Still in ${tag}`);
  await expect(text(bob, `Still in ${tag}`)).toBeVisible({ timeout: 90_000 });

  await askToDelete(alice, 'Delete group', `Delete ${club}?`);
  await text(alice, 'Delete', { exact: true }).last().tap();
  await expect(alice.screen.getByLabel('New chat')).toBeVisible({ timeout: 60_000 });
  await expect(row(alice, club)).toHaveCount(0);
  await expect(text(bob, 'Alice left.')).toBeVisible({ timeout: 90_000 });

  await askToDelete(bob, 'Delete group', `Delete ${club}?`);
  await text(bob, 'Delete', { exact: true }).last().tap();
  await expect(bob.screen.getByLabel('New chat')).toBeVisible({ timeout: 60_000 });
  await expect(row(bob, club)).toHaveCount(0);
  await wait(30);
  await expect(row(alice, club)).toHaveCount(0);
  await expect(carol.screen.getByLabel('New chat').or(carol.screen.getByLabel('Attach photo or file')).first()).toBeVisible();
});
