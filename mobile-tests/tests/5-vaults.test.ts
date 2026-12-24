import { expect, test, type Phone } from './support/phones';
import { adb, fill, joinSpace, openChannel, openTab, send, setOffline, text, tapAdd } from './support/haydn';

// Needs Alice and Bob from 1-chat.test.ts. Makes a Space of its own.
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const tag = Date.now().toString(36).slice(-4);
const space = `Vaults ${tag}`;
const vault = `safe-${tag}`;
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

test.describe.configure({ mode: 'serial' });
test.afterAll(({ phones: { bob } }) => setOffline(bob, false));

async function tap(phone: Phone, label: string, last = false) {
  const found = last ? text(phone, label).last() : text(phone, label).first();
  for (let i = 0; i < 8 && !(await found.isVisible()); i++) await phone.screen.swipe('up');
  await found.tap();
}

async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Drag handle')).not.toBeVisible();
}

async function createVault(phone: Phone, name: string) {
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await phone.screen.getByLabel('Create channel').tap();
  await fill(phone.screen.getByRole('textfield').first(), name);
  await phone.screen.keyboard.hide();
  await tap(phone, 'Private vault', true);
  await tap(phone, 'Create Channel', true);
  await openChannel(phone, name);
  await text(phone, 'Activate encrypted vault').first().tap();
  await text(phone, 'Bob').last().tap();
  await text(phone, 'Activate encrypted vault').last().tap();
  await expect(text(phone, 'Private vault · Encrypted')).toBeVisible({ timeout: 60_000 });
}

test('a vault renamed while an invited phone is offline is still offered there', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openTab(alice, 'Spaces');
  await tapAdd(alice);
  await text(alice, 'Create Space').first().tap();
  await fill(alice.screen.getByRole('textfield').first(), space);
  await fill(alice.screen.getByRole('textfield').last(), HUB);
  await alice.screen.keyboard.hide();
  await text(alice, 'Create Space').last().tap();
  await text(alice, 'Invite').first().tap();
  const [id, code] = [await text(alice, /^sp-[0-9a-f]{32}$/).getText(), await text(alice, /^[0-9a-f]{24}$/).getText()];
  await alice.screen.getByLabel('Close sheet').first().tap();
  await joinSpace(bob, space, `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`);
  setOffline(bob, true);
  try {
    await createVault(alice, vault);
    await alice.screen.getByLabel('Space info and members').tap();
    await tap(alice, 'Channel settings');
    await fill(alice.screen.getByRole('textfield').first(), `new-${vault}`);
    await alice.screen.keyboard.hide();
    await tap(alice, 'Save channel');
    await expect(text(alice, 'Channel settings saved.')).toBeVisible();
    await closeSheet(alice);
  } finally {
    setOffline(bob, false);
  }
  await openChannel(bob, `new-${vault}`);
  await text(bob, 'Use this group').first().tap({ timeout: 60_000 });
  await expect(text(bob, 'Private vault · Encrypted')).toBeVisible();
  await send(alice, `Renamed ${tag}`);
  await expect(text(bob, `Renamed ${tag}`)).toBeVisible();
  await send(bob, `Found it ${tag}`);
  await expect(text(alice, `Found it ${tag}`)).toBeVisible();
});

test('a vault deleted and made again under its name starts empty and works', async ({ phones: { alice, bob } }) => {
  test.setTimeout(240_000);
  await openChannel(alice, `new-${vault}`);
  await alice.screen.getByLabel('Space info and members').tap();
  await tap(alice, 'Channel settings');
  await tap(alice, 'Delete channel');
  await expect(text(alice, 'Cancel')).toBeVisible();
  await tap(alice, 'Delete channel', true);
  await expect(text(alice, 'Channel deleted.')).toBeVisible();
  await closeSheet(alice);
  await wait(25);
  await createVault(alice, `new-${vault}`);
  await send(alice, `Second vault ${tag}`);
  await openTab(bob, 'Spaces');
  await openChannel(bob, `new-${vault}`);
  await text(bob, 'Use this group').first().tap({ timeout: 90_000 });
  await expect(text(bob, 'Private vault · Encrypted')).toBeVisible();
  await expect(text(bob, `Second vault ${tag}`)).toBeVisible({ timeout: 60_000 });
  await expect(text(bob, `Renamed ${tag}`)).not.toBeVisible();
  await send(bob, `In the second ${tag}`);
  await expect(text(alice, `In the second ${tag}`)).toBeVisible();
  await expect(text(alice, `Found it ${tag}`)).not.toBeVisible();
});
