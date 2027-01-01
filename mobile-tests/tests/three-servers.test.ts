import { APP, expect, type Phone } from './support/phones';
import { adb, createAccount, fill, openActions, openChat, openTab, pushFixture, inviteLink, send, settingsRow, text } from './support/haydn';
import { startOver, test } from './support/three';

startOver();

// Alice only uses the first server, Bob and Carol only the second one.
const HERS = 'http://10.0.2.2:8787';
const THEIRS = 'http://10.0.2.2:8791';
// Over https the app adds the other server from the signed list, so they would have both in common. See 9-one-listed-server.
test.skip(!!process.env.HAYDN_LOCAL_HTTPS, 'needs servers that are on no list');

/** Opens an invite of Alice on a phone that doesn't know her server. */
async function accept(alice: Phone, guest: Phone, name: string) {
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await expect(text(alice, 'Copy link')).toBeVisible();
  await guest.openUrl(await inviteLink(alice));
  const request = text(guest, /^Send (private )?request$/);
  await expect(request).toBeVisible();
  await guest.screen.keyboard.hide();

  // Saying no sends nothing.
  await request.tap();
  await expect(text(guest, 'Use another server?')).toBeVisible();
  await expect(text(guest, HERS)).toBeVisible();
  await text(guest, 'Cancel').tap();
  await expect(text(guest, 'Use another server?')).toHaveCount(0);
  await new Promise((done) => setTimeout(done, 20_000));
  await expect(text(alice, /^Requests \(/)).toHaveCount(0);

  await request.tap();
  await expect(text(guest, 'Use another server?')).toBeVisible();
  await text(guest, 'Send request').last().tap();
  await text(alice, 'Requests (1)').tap({ timeout: 45_000 });
  await text(alice, 'Accept').tap();
  await expect(text(alice, 'Only people in this chat can read messages')).toBeVisible();
  await openChat(guest, 'Alice');
  await send(guest, `${name} from the other server`);
  await expect(text(alice, `${name} from the other server`)).toHaveCount(1, { timeout: 60_000 });
  await send(alice, `Welcome ${name}`);
  await expect(text(guest, `Welcome ${name}`)).toHaveCount(1);
}

test('two people without a common server can chat', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await createAccount(alice, 'Alice', undefined, HERS);
  await createAccount(bob, 'Bob', undefined, THEIRS);
  await accept(alice, bob, 'Bob');
});

test('a file reaches someone on another server', async ({ phones: { alice, bob } }) => {
  test.setTimeout(120_000);
  const notes = `haydn-notes-${Date.now().toString(36).slice(-4)}.txt`;
  pushFixture(bob, 'notes.txt', `/sdcard/Download/${notes}`);
  await bob.screen.getByLabel('Attach photo or file').tap();
  await text(bob, 'File').tap();
  await text(bob, notes).first().tap();
  await expect(text(bob, 'Send file?')).toBeVisible();
  await text(bob, 'Send').tap();
  await expect(text(alice, notes).last()).toBeVisible();
  await openActions(alice, notes);
  await alice.screen.getByLabel('Save file').tap();
  await text(alice, /^save$/i).tap();
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
  await expect.poll(() => adb(alice, 'shell', `cat /sdcard/Download/${notes}`)).toContain('Haydn two-phone test file');
  // Or copies would soon fill the picker's first screen.
  for (const phone of [alice, bob]) adb(phone, 'shell', `rm /sdcard/Download/${notes}`);
});

test('the chat still works after a restart, and the server list can still be changed', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  await bob.terminateApp(APP);
  await bob.launchApp(APP);
  await openTab(bob, 'You');
  await (await settingsRow(bob, 'Server addresses')).tap();
  // Alice's server was not added to Bob's own list. He can add it, and remove it again while the chat still uses it.
  for (const [list, status] of [[`${THEIRS}, ${HERS}`, /\(2 of 2\)/], [THEIRS, /\(1 of 1\)/]] as const) {
    await fill(bob.screen.getByRole('textfield').last(), list);
    await bob.screen.keyboard.hide();
    await text(bob, 'Save servers').scrollIntoViewIfNeeded();
    // A server that was just added is first asked for a username, and can't be removed until then.
    await expect.poll(async () => {
      await text(bob, 'Save servers').tap();
      return expect(text(bob, 'Saved')).toBeVisible({ timeout: 8_000 }).then(() => true, () => false);
    }, { timeout: 60_000 }).toBe(true);
    await expect(text(bob, status).first()).toBeVisible();
  }
  await bob.screen.pressButton('BACK');
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await send(bob, 'After the restart');
  await expect(text(alice, 'After the restart')).toHaveCount(1);
});

test('group members on different servers find each other', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(300_000);
  await createAccount(carol, 'Carol', undefined, THEIRS);
  await accept(alice, carol, 'Carol');
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'New group').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), 'Two servers');
  await alice.screen.keyboard.hide();
  await text(alice, 'Bob').last().tap();
  await text(alice, 'Carol').last().tap();
  await text(alice, 'Create group').last().tap();
  for (const phone of [bob, carol]) {
    await openTab(phone, 'Chats');
    await expect(text(phone, 'Two servers').first()).toBeVisible({ timeout: 90_000 });
    await text(phone, 'Two servers').first().tap();
  }
  const people = [[alice, 'Alice'], [bob, 'Bob'], [carol, 'Carol']] as const;
  for (const [phone, name] of people) {
    await send(phone, `${name} says hello`);
    for (const [other] of people) await expect(text(other, `${name} says hello`)).toHaveCount(1, { timeout: 90_000 });
  }
});
