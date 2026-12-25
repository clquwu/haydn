import { expect, test, type Phone } from './support/phones';
import { adb, field, fill, openActions, openChannel, openTab, send, tapAdd, text } from './support/haydn';

// Needs the two accounts from 1-chat.test.ts. The ways into a Space, and its pinned messages.
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const tag = Date.now().toString(36).slice(-4);
const name = `Links ${tag}`;
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
let id = '';
let code = '';

async function joinForm(phone: Phone) {
  await openTab(phone, 'Spaces');
  await tapAdd(phone);
  await text(phone, 'Join Space').first().tap();
  await expect(text(phone, 'Space ID or invite link')).toBeVisible();
}

async function leave(phone: Phone) {
  await openChannel(phone, 'general');
  await phone.screen.getByLabel('Space info and members').tap();
  await text(phone, 'Leave Space').first().scrollIntoViewIfNeeded();
  await text(phone, 'Leave Space').first().tap();
  await expect(text(phone, 'Cancel')).toBeVisible();
  await text(phone, 'Leave Space').last().tap();
  await expect(text(phone, name)).not.toBeVisible();
}

test('a copied link can be pasted, and fills in the form', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(field(alice, 0), name);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await expect(text(alice, name).first()).toBeVisible();
  await text(alice, 'Invite').first().tap();
  id = await text(alice, /^sp-[0-9a-f]{32}$/).getText();
  code = await text(alice, /^[0-9a-f]{24}$/).getText();
  await text(alice, 'Copy invite link').tap();
  await text(alice, 'Share invite link').tap();
  await expect(text(alice, new RegExp(`Join ${name} on Haydn`)).first()).toBeVisible();
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
  await alice.screen.getByLabel('Close sheet').first().tap();
  // What the button copied, seen in the owner's own form.
  await joinForm(alice);
  await field(alice, 0).tap();
  adb(alice, 'shell', 'input keyevent KEYCODE_PASTE');
  await expect.poll(() => field(alice, 0).getText()).toContain(id);
  await expect.poll(() => field(alice, 1).getText()).toContain(code);
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Close sheet').first().tap();

  await joinForm(bob);
  await fill(field(bob, 0), `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`);
  await expect.poll(() => field(bob, 1).getText()).toContain(code);
  await expect.poll(() => field(bob, 2).getText()).toContain(HUB);
  await bob.screen.keyboard.hide();
  await text(bob, 'Join Space').last().tap();
  await expect(text(bob, '2 members')).toBeVisible();
});

test('broken links and wrong codes don’t let anybody in, and typing the ID and code does', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(bob, 'Spaces');
  await leave(bob);
  // Android's own short notice says that the link isn't complete. Nothing opens.
  await bob.openUrl(`haydn://space/?code=${code}`);
  await wait(3);
  await expect(text(bob, 'Space ID or invite link')).not.toBeVisible();

  await joinForm(bob);
  await fill(field(bob, 0), 'haydn://space/');
  await bob.screen.keyboard.hide();
  await expect(text(bob, 'Check the link or enter the Space ID and invite code.')).toBeVisible();
  await fill(field(bob, 0), id);
  await fill(field(bob, 1), code.replace(/./g, 'a'));
  await fill(field(bob, 2), HUB);
  await bob.screen.keyboard.hide();
  await text(bob, 'Join Space').last().tap();
  await expect(text(bob, /^(Check the hub address and Space details|.*invite)/i).last()).toBeVisible();
  await expect(text(bob, 'Space ID or invite link')).toBeVisible();
  await fill(field(bob, 2), 'not an address');
  await bob.screen.keyboard.hide();
  await expect(text(bob, 'Use an HTTPS address or a local test hub.')).toBeVisible();
  await fill(field(bob, 2), HUB);
  await fill(field(bob, 1), code);
  await bob.screen.keyboard.hide();
  await text(bob, 'Join Space').last().tap();
  await expect(text(bob, '2 members')).toBeVisible();
  await expect(text(alice, name).first()).toBeVisible();
});

test('the list of pinned messages is empty at first, and again once the pinned message is deleted', async ({ phones: { alice, bob } }) => {
  test.setTimeout(200_000);
  await openTab(alice, 'Spaces');
  await openChannel(alice, 'general');
  await openChannel(bob, 'general');
  const pins = async (phone: Phone, expected: string) => {
    await phone.screen.keyboard.hide();
    await phone.screen.getByLabel('Pinned messages').tap();
    await expect(text(phone, expected).last()).toBeVisible();
    await phone.screen.getByLabel('Close sheet').first().tap();
  };
  await pins(bob, 'No pinned messages yet.');
  await send(alice, `To pin ${tag}`);
  await alice.screen.keyboard.hide();
  await openActions(alice, `To pin ${tag}`);
  await alice.screen.getByLabel('Pin message').tap();
  await expect(bob.screen.getByLabel('Pinned', { exact: true })).toBeVisible({ timeout: 30_000 });
  await pins(bob, `To pin ${tag}`);
  await openActions(bob, `To pin ${tag}`);
  await bob.screen.getByLabel('Reply to message').tap();
  await send(bob, `Answer ${tag}`);
  await expect(text(alice, `Answer ${tag}`)).toBeVisible();
  await alice.screen.keyboard.hide();
  await openActions(alice, `To pin ${tag}`);
  await alice.screen.getByLabel('Delete message').tap();
  await text(alice, 'Delete').last().tap();
  await expect(bob.screen.getByLabel('Pinned', { exact: true })).not.toBeVisible({ timeout: 30_000 });
  await pins(bob, 'No pinned messages yet.');
  // The answer stays, without the words it answered.
  await expect(text(bob, `Answer ${tag}`)).toBeVisible();
  await expect(text(bob, `To pin ${tag}`)).not.toBeVisible();
});
