import { expect, type Phone } from './support/phones';
import { adb, createAccount, fill, joinSpace, openChannel, openChat, openTab, send, setOffline, tapAdd, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';
import { befriend, startOver, test } from './support/three';

startOver();

const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const tag = Date.now().toString(36).slice(-4);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

async function tap(phone: Phone, label: string, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  for (let i = 0; i < 8 && !(await found.isVisible()); i++) await phone.screen.swipe('up');
  await found.tap();
}

test('a vault made again for somebody else is not offered to who was in the first one', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(600_000);
  await createAccount(alice, 'Alice');
  await befriend(alice, bob, 'Bob');
  await befriend(alice, carol, 'Carol');
  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), `Again ${tag}`);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  const [id, code] = [await text(alice, /^sp-[0-9a-f]{32}$/).getText(), await text(alice, /^[0-9a-f]{24}$/).getText()];
  await alice.screen.getByLabel('Close Invite people').tap();
  const link = `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`;
  await joinSpace(bob, `Again ${tag}`, link);
  await carol.openUrl(link);
  await text(carol, 'Join Space').last().tap();
  await expect(text(carol, '3 members')).toBeVisible();

  const make = async (member: string) => {
    const channels = alice.screen.getByLabel('Show channels or swipe right');
    if (await channels.isVisible()) await channels.tap();
    await alice.screen.getByLabel('Create channel').tap();
    await fill(alice.screen.getByRole('textfield').first(), `box-${tag}`);
    await alice.screen.keyboard.hide();
    await tap(alice, 'Private vault', true);
    await tap(alice, 'Create Channel', true);
    await openChannel(alice, `box-${tag}`);
    await text(alice, 'Activate encrypted vault').first().tap();
    await text(alice, member).last().tap();
    await text(alice, 'Activate encrypted vault').last().tap();
    await expect(text(alice, 'Private vault · Encrypted')).toBeVisible({ timeout: 60_000 });
  };
  await make('Bob');
  await openChannel(bob, `box-${tag}`);
  await text(bob, 'Use this group').first().tap({ timeout: 60_000 });
  await send(bob, `Bob in the first ${tag}`);
  await expect(text(alice, `Bob in the first ${tag}`)).toBeVisible();

  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Space info and members').tap();
  await tap(alice, 'Channel settings');
  await tap(alice, 'Delete channel');
  await expect(text(alice, 'Cancel')).toBeVisible();
  await tap(alice, 'Delete channel', true);
  await expect(text(alice, 'Channel deleted.')).toBeVisible();
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
  await wait(25);
  await make('Carol');
  await send(alice, `Only for Carol ${tag}`);
  await openChannel(carol, `box-${tag}`);
  await text(carol, 'Use this group').first().tap({ timeout: 90_000 });
  await expect(text(carol, `Only for Carol ${tag}`)).toBeVisible({ timeout: 60_000 });
  await send(carol, `Carol is in ${tag}`);
  await expect(text(alice, `Carol is in ${tag}`)).toBeVisible();

  await openTab(bob, 'Spaces');
  await openChannel(bob, `box-${tag}`);
  await wait(15);
  await expect(text(bob, 'Use this group')).not.toBeVisible();
  for (const words of ['Only for Carol', 'Carol is in']) await expect(text(bob, `${words} ${tag}`)).not.toBeVisible();
  await expect(text(alice, `Bob in the first ${tag}`)).not.toBeVisible();
});

test('long messages waiting for somebody with a new phone do not hold up the others', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(900_000);
  const words = await readWords(bob);
  await wait(12);
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  setOffline(alice, true);
  try {
    // Close to 1 KB each, which is as much as typing in a test allows in good time.
    for (let i = 1; i <= 25; i++) await send(alice, `Waiting ${i} ${tag} ${'and so on '.repeat(90)}`);
    emptyPhone(bob);
    await restoreFrom(bob, 'Bob', words, RELAY);
  } finally {
    setOffline(alice, false);
  }
  await openTab(alice, 'Chats');
  await openChat(alice, 'Carol');
  await send(alice, `Carol gets this ${tag}`);
  await openTab(carol, 'Chats');
  await expect(text(carol, new RegExp(`Carol gets this ${tag}`)).first()).toBeVisible({ timeout: 60_000 });
  // What waited goes to the new phone once the chat goes on there.
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await expect(text(alice, 'Bob set up Haydn on a new phone.')).toBeVisible({ timeout: 300_000 });
  await openTab(bob, 'Chats');
  await openChat(bob, 'Alice');
  await expect(text(bob, new RegExp(`^Waiting 25 ${tag}`))).toBeVisible({ timeout: 180_000 });
});
