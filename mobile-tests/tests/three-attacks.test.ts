import { execFileSync } from 'node:child_process';
import { expect, serial, type Phone } from './support/phones';
import { createAccount, fill, inviteLink, openChannel, openChat, openTab, send, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';
import { befriend, startOver, test } from './support/three';

/*
 * Carol's phone runs an app that breaks the rules, see scripts/attacks.py. The apps of Alice and Bob are the usual ones, and have to
 * refuse what it sends. HAYDN_ATTACKER_APK: that app, only for this test. HAYDN_USUAL_APK: what Carol's phone gets back.
 * It takes two commands as messages: `#vault SPACE` makes a vault's group without being an admin, `#keys GROUP` sends a new key
 * for a group.
 */
startOver();
const attacker = process.env.HAYDN_ATTACKER_APK ?? '';
const usual = process.env.HAYDN_USUAL_APK ?? '';
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const MINUTE = 60_000;
const tag = Date.now().toString(36).slice(-4);
const [space, group] = [`Safe ${tag}`, `Trip ${tag}`];
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const install = (phone: Phone, apk: string) => execFileSync('adb', ['-s', serial(phone), 'install', '-r', '-d', apk], { encoding: 'utf8' });

test.skip(!attacker || !usual, 'needs the app that breaks the rules');
test.beforeAll(({ carol }) => { install(carol, attacker); });
test.afterAll(({ carol }) => { install(carol, usual); });

/** A command isn't shown as a message. */
async function command(phone: Phone, words: string) {
  await fill(phone.screen.getByRole('textfield').last(), words);
  await phone.screen.getByLabel('Send message').tap();
}

test('a vault from somebody who is no admin of the Space is not offered', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(12 * MINUTE);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  await befriend(bob, carol, 'Carol');
  await openTab(alice, 'Spaces');
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), space);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap({ timeout: MINUTE });
  const [id, code] = [await text(alice, /^sp-[0-9a-f]{32}$/).getText(), await text(alice, /^[0-9a-f]{24}$/).getText()];
  await alice.screen.getByLabel('Close Invite people').tap();
  for (const phone of [bob, carol]) {
    await phone.openUrl(`haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`);
    await text(phone, 'Join Space').last().tap();
    await expect(text(phone, 'Join Space')).not.toBeVisible();
  }
  await openTab(carol, 'Chats');
  await openChat(carol, 'Bob');
  await command(carol, `#vault ${space}`);
  // It arrives, as a group like any other. In a new chat, its key waits until Carol's phone has checked Bob's account.
  await openTab(bob, 'Chats');
  await expect(text(bob, `${space} · #core-vault`).first()).toBeVisible({ timeout: 4 * MINUTE });
  await openTab(bob, 'Spaces');
  await openChannel(bob, 'core-vault');
  await expect(text(bob, 'Ask the owner to activate this private vault.')).toBeVisible({ timeout: MINUTE });
  await wait(20);
  await expect(text(bob, 'Use this group')).not.toBeVisible();
});

test('a new key for a group does not count from another phone of its maker', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(12 * MINUTE);
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), group);
  await alice.screen.keyboard.hide();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Create group').last().tap();
  await openChat(bob, group);
  await send(alice, `Before ${tag}`);
  await expect(text(bob, `Before ${tag}`)).toBeVisible({ timeout: MINUTE });

  // Somebody found Alice's 24 words. They remove no phone, so that nobody notices.
  const words = await readWords(alice);
  // The list with the group is saved up to 50 seconds after the change.
  await wait(75);
  emptyPhone(carol);
  await restoreFrom(carol, 'Alice', words, RELAY, false, false);
  await expect(text(carol, group).first()).toBeVisible({ timeout: 90_000 });
  await openTab(carol, 'Chats');
  await carol.screen.getByLabel('New chat').tap();
  await text(carol, 'Create one-time invite').tap();
  await expect(text(carol, 'Copy link')).toBeVisible();
  await openTab(bob, 'Chats');
  await bob.openUrl(await inviteLink(carol));
  await text(bob, /^Send (private )?request$/).tap({ timeout: MINUTE });
  await text(carol, 'Requests (1)').tap({ timeout: MINUTE });
  await text(carol, 'Accept').tap();
  await expect(text(carol, 'Only people in this chat can read messages')).toBeVisible({ timeout: MINUTE });
  await command(carol, `#keys ${group}`);
  await send(carol, `Sent the key ${tag}`);
  await openTab(bob, 'Chats');
  await expect(text(bob, new RegExp(`Sent the key ${tag}`)).first()).toBeVisible({ timeout: MINUTE });

  // What Bob writes is still for the real group, and he still reads what comes from it.
  await openChat(bob, group);
  await openChat(alice, group);
  await send(bob, `Bob after it ${tag}`);
  await expect(text(alice, `Bob after it ${tag}`)).toBeVisible({ timeout: MINUTE });
  await send(alice, `Alice after it ${tag}`);
  await expect(text(bob, `Alice after it ${tag}`)).toBeVisible({ timeout: MINUTE });
});
