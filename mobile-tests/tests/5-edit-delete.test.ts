import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, offers, openActions, openChat, openTab, send, setOffline, tapAction, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts and the group from 4-groups-spaces.test.ts.
const tag = Date.now().toString(36).slice(-4);
const gone = 'Message deleted';

async function edit(phone: Phone, from: string, to: string) {
  await openActions(phone, from);
  await tapAction(phone, 'Edit message');
  await fill(phone.screen.getByRole('textfield').last(), to);
  await phone.screen.keyboard.hide();
  await text(phone, 'Save changes').tap();
  await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible();
}

async function remove(phone: Phone, message: string) {
  await openActions(phone, message);
  await tapAction(phone, 'Delete message');
  await expect(text(phone, 'Delete for everyone?')).toBeVisible();
  await text(phone, 'Delete').last().tap();
  await expect(text(phone, message)).not.toBeVisible();
}

async function open(phones: { alice: Phone; bob: Phone }, group = false) {
  for (const [phone, other] of [[phones.alice, 'Bob'], [phones.bob, 'Alice']] as const) {
    await openTab(phone, 'Chats');
    if (group) await text(phone, /^Trip /).first().tap();
    else await openChat(phone, other);
    await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible();
  }
}

test.afterAll(({ phones: { alice, bob } }) => { for (const phone of [alice, bob]) setOffline(phone, false); });

test('an edited message changes on both phones, also in a quote', async ({ phones }) => {
  const { alice, bob } = phones;
  await open(phones);
  await send(alice, `Meet at 5 ${tag}`);
  await expect(text(bob, `Meet at 5 ${tag}`)).toBeVisible();
  expect(await offers(bob, `Meet at 5 ${tag}`, 'Edit message')).toBe(false);
  expect(await offers(bob, `Meet at 5 ${tag}`, 'Delete message')).toBe(false);
  await openActions(bob, `Meet at 5 ${tag}`);
  await tapAction(bob, 'Reply to message');
  await send(bob, `Fine ${tag}`);
  await expect(text(alice, `Fine ${tag}`)).toBeVisible();
  await edit(alice, `Meet at 5 ${tag}`, `Meet at 6 ${tag}`);
  for (const phone of [alice, bob]) {
    await expect(text(phone, `Meet at 6 ${tag}`)).toHaveCount(2);
    await expect(text(phone, `Meet at 5 ${tag}`)).toHaveCount(0);
    await expect(text(phone, /^Edited/)).toBeVisible();
  }
});

test('a message deleted for everyone is gone on both phones and stays gone', async ({ phones }) => {
  const { alice, bob } = phones;
  await open(phones);
  await send(bob, `Oops ${tag}`);
  await expect(text(alice, `Oops ${tag}`)).toBeVisible();
  await remove(bob, `Oops ${tag}`);
  await expect(text(alice, `Oops ${tag}`)).not.toBeVisible();
  for (const phone of [alice, bob]) await expect(text(phone, gone)).toBeVisible();
  adb(alice, 'shell', 'am', 'force-stop', APP);
  await alice.launchApp(APP);
  await expect(text(alice, new RegExp(gone)).first()).toBeVisible();
  await openChat(alice, 'Bob');
  await expect(text(alice, gone)).toBeVisible();
  await expect(text(alice, `Oops ${tag}`)).not.toBeVisible();
});

test('a message that was not sent yet can be taken back without a trace', async ({ phones }) => {
  const { alice, bob } = phones;
  await open(phones);
  const before = await text(bob, gone).count();
  setOffline(alice, true);
  await send(alice, `Never sent ${tag}`);
  await edit(alice, `Never sent ${tag}`, `Still not sent ${tag}`);
  await remove(alice, `Still not sent ${tag}`);
  // A reaction waits for the connection too.
  await openActions(alice, `Fine ${tag}`);
  await text(alice, '👍').tap();
  setOffline(alice, false);
  await send(alice, `After that ${tag}`);
  await expect(text(bob, `After that ${tag}`)).toBeVisible({ timeout: 45_000 });
  await expect(text(bob, /👍/).first()).toBeVisible();
  await expect(text(bob, new RegExp(`ot sent ${tag}|ever sent ${tag}`))).toHaveCount(0);
  await expect(text(bob, gone)).toHaveCount(before);
});

test('a phone that was offline only gets what is left', async ({ phones }) => {
  const { alice, bob } = phones;
  await open(phones);
  await send(alice, `Seen ${tag}`);
  await expect(text(bob, `Seen ${tag}`)).toBeVisible();
  setOffline(bob, true);
  await send(alice, `Draft ${tag}`);
  await send(alice, `Secret ${tag}`);
  await edit(alice, `Draft ${tag}`, `Final ${tag}`);
  await remove(alice, `Secret ${tag}`);
  await remove(alice, `Seen ${tag}`);
  setOffline(bob, false);
  await expect(text(bob, `Final ${tag}`)).toBeVisible({ timeout: 45_000 });
  await expect(text(bob, new RegExp(`(Draft|Secret|Seen) ${tag}`))).toHaveCount(0);
});

test('editing and deleting work in a group', async ({ phones }) => {
  const { alice, bob } = phones;
  await open(phones, true);
  await send(alice, `Plan A ${tag}`);
  await expect(text(bob, `Plan A ${tag}`)).toBeVisible();
  expect(await offers(bob, `Plan A ${tag}`, 'Delete message')).toBe(false);
  await edit(alice, `Plan A ${tag}`, `Plan B ${tag}`);
  await expect(text(bob, `Plan B ${tag}`)).toBeVisible();
  await expect(text(bob, `Plan A ${tag}`)).not.toBeVisible();
  await remove(alice, `Plan B ${tag}`);
  await expect(text(bob, `Plan B ${tag}`)).not.toBeVisible();
  await expect(text(bob, gone)).toBeVisible();
});
