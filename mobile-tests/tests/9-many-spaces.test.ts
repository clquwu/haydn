import { expect, test, type Phone } from './support/phones';
import { adb, createAccount, field, fill, joinSpace, openChannel, openTab, send, startOver, tapAdd, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';

test.describe.configure({ mode: 'serial' });

/*
 * A restore with many Spaces: each needs new keys for its own account, and the SDK opens at most 8 things in the whole app.
 * Empties both phones. HAYDN_SPACES: how many (8), half of them made by Alice and half by Bob, on both servers in turn.
 */
const HUBS = [process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788', process.env.HAYDN_HUB2_URL ?? 'http://10.0.2.2:8789'];
const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const MANY = Number(process.env.HAYDN_SPACES ?? 8);
const MINUTE = 60_000;
const tag = Date.now().toString(36).slice(-4);
const all = Array.from({ length: MANY }, (_, n) => ({ name: `Space ${n + 1} ${tag}`, isBobs: n % 2 === 1, hub: HUBS[(n >> 1) % 2] }));
const LATER = 'Your Spaces open over the next hours, so they’re harder to connect.';

const sdk = (phone: Phone) => adb(phone, 'logcat', '-d', '-s', 'HaydnSdk:*').split('\n').filter((line) => line.includes('HaydnSdk:')).map((line) => line.split('HaydnSdk: ')[1]);
function nothingRefused(phone: Phone, when: string) {
  const lines = sdk(phone);
  console.log(`SDK ${when}: ${lines.filter((line) => line.startsWith('Opened')).length} opened, no room ${lines.filter((line) => line.startsWith('No room for')).length} times`);
  expect(lines.filter((line) => /^(The SDK refused|Gave up waiting)/.test(line)), when).toEqual([]);
}
async function showChannels(phone: Phone) {
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
}
async function closeSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  for (let i = 0; i < 4 && await phone.screen.getByLabel('Drag handle').isVisible(); i++) {
    adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
    await new Promise((done) => setTimeout(done, 1_000));
  }
}
async function create(phone: Phone, name: string, hub: string, myName: string) {
  await openTab(phone, 'Spaces');
  await showChannels(phone);
  await tapAdd(phone);
  await text(phone, 'Create Space').first().tap();
  await fill(field(phone, 0), name);
  await fill(field(phone, 2), myName);
  await fill(field(phone, 3), hub);
  await phone.screen.keyboard.hide();
  await text(phone, 'Create Space').last().tap();
  await expect(text(phone, name).first()).toBeVisible({ timeout: 45_000 });
  await showChannels(phone);
  await text(phone, 'Invite').first().tap();
  const id = await text(phone, /^sp-[0-9a-f]{32}$/).getText();
  const code = await text(phone, /^[0-9a-f]{24}$/).getText();
  await closeSheet(phone);
  return `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(hub)}`;
}
/** Its name is in the row of Spaces across the top, which can be wider than the screen. */
async function openSpace(phone: Phone, name: string) {
  await openTab(phone, 'Spaces');
  await showChannels(phone);
  const row = text(phone, name).first();
  if (!(await row.isVisible())) {
    const [, w = '1080', h = '2400'] = adb(phone, 'shell', 'wm size').match(/(\d+)x(\d+)/) ?? [];
    const [width, height] = [Number(w), Number(h)];
    const [left, right, y] = [Math.round(width * 0.15), Math.round(width * 0.85), Math.round(height * 0.10)];
    for (let i = 0; i < 6 && !(await row.isVisible()); i++) adb(phone, 'shell', `input swipe ${left} ${y} ${right} ${y} 250`);
    for (let i = 0; i < 12 && !(await row.isVisible()); i++) adb(phone, 'shell', `input swipe ${right} ${y} ${left} ${y} 250`);
  }
  await expect(row).toBeVisible({ timeout: 10_000 });
  await row.tap();
  await openChannel(phone, 'general');
}

test.beforeAll(async ({ phones: { alice, bob } }) => {
  await startOver(alice, bob);
  for (const phone of [alice, bob]) { adb(phone, 'logcat', '-G', '16M'); adb(phone, 'logcat', '-c'); }
});

test(`${MANY} Spaces come back after a restore, each with new keys, and work`, async ({ phones: { alice, bob } }) => {
  test.setTimeout((12 + 4 * MANY) * MINUTE);
  await createAccount(alice, 'Alice');
  await createAccount(bob, 'Bob');
  for (const { name, isBobs, hub } of all) {
    const [maker, guest] = isBobs ? [bob, alice] : [alice, bob];
    await joinSpace(guest, name, await create(maker, name, hub, isBobs ? 'Bob' : 'Alice'));
  }
  // The contact list is saved up to 50 s after a change.
  await new Promise((done) => setTimeout(done, 75_000));
  const words = await readWords(bob);
  nothingRefused(bob, 'before the restore');

  emptyPhone(bob, false);
  adb(bob, 'logcat', '-c');
  await restoreFrom(bob, 'Bob', words, RELAY);
  await openTab(bob, 'Spaces');
  await expect(text(bob, LATER)).toBeVisible({ timeout: MINUTE });
  const began = Date.now();
  await text(bob, 'Open all now').tap();
  await expect(text(bob, LATER)).not.toBeVisible({ timeout: 3 * MINUTE });
  console.log(`RESTORE: ${MANY} Spaces were open ${Date.now() - began} ms after the tap`);
  nothingRefused(bob, 'after the restore');

  for (const { name } of all) {
    await openSpace(bob, name);
    await openSpace(alice, name);
    await send(bob, `Back in ${name}`);
    await expect(text(alice, `Back in ${name}`)).toBeVisible({ timeout: MINUTE });
  }
  nothingRefused(bob, 'at the end');
});
