import { APP, expect, test } from './support/phones';
import { createAccount, fill, inviteLink, openChat, openTab, send, startOver, text } from './support/haydn';
import { address, localServers } from './support/local-servers';
import { emptyPhone, readWords, restoreFrom } from './support/restore';

test.describe.configure({ mode: 'serial' });

// Two servers of its own, one of which is down whenever it matters. Empties both phones.
const ONE = 8797;
const TWO = 8798;
const { start, stop, allow, ask, stopAll } = localServers('restore');
const both = `${address(ONE)}, ${address(TWO)}`;
const tag = Date.now().toString(36).slice(-4);
const names = (port: number) => ask(port, 'SELECT handle FROM handles ORDER BY handle');
let words = '';

test.beforeAll(({ phones: { alice, bob } }) => startOver(alice, bob));
test.beforeAll(async ({ phones: { alice, bob } }) => {
  await start(ONE, TWO);
  await start(TWO, ONE);
  for (const phone of [alice, bob]) for (const port of [ONE, TWO]) allow(phone, port);
});
test.afterAll(stopAll);

test('a username changed while a server is down is the same on both later', async ({ phones: { alice, bob } }) => {
  test.setTimeout(420_000);
  await createAccount(alice, 'Alice', undefined, both);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, both);
  await text(alice, 'Requests (1)').tap();
  await text(alice, 'Accept').tap();
  await openChat(bob, 'Alice');
  await send(bob, 'Before the restore');
  await expect(text(alice, 'Before the restore')).toBeVisible();

  const publish = async (name: string, status: string | RegExp = `Active: @${name}`) => {
    await openTab(bob, 'You');
    const field = bob.screen.getByRole('textfield').last();
    if (!(await text(bob, /^(Publish|Update) username$/).isVisible())) await text(bob, 'Username').first().tap();
    await fill(field, name);
    await bob.screen.keyboard.hide();
    await text(bob, /^(Publish|Update) username$/).tap();
    await expect(text(bob, status).first()).toBeVisible({ timeout: 45_000 });
  };
  await publish(`old_${tag}`);
  await expect.poll(() => `${names(ONE)} ${names(TWO)}`, { timeout: 60_000 }).toBe(`old_${tag} old_${tag}`);
  await stop(TWO);
  await publish(`new_${tag}`, 'Waiting for username to be set');
  await start(TWO, ONE);
  await expect.poll(() => `${names(ONE)} ${names(TWO)}`, { timeout: 120_000 }).toBe(`new_${tag} new_${tag}`);
  await expect(text(bob, `Active: @new_${tag}`).first()).toBeVisible({ timeout: 60_000 });
  words = await readWords(bob);
  // The contact list is saved up to 50 s after a change.
  await new Promise((done) => setTimeout(done, 75_000));
});

test('a restore that is cut off while a server is down can be started again', async ({ phones: { bob } }) => {
  test.setTimeout(420_000);
  emptyPhone(bob);
  await stop(ONE);
  await restoreFrom(bob, 'Bob', words, both, true);
  await bob.launchApp(APP);
  const chats = bob.screen.getByLabel('New chat');
  const form = text(bob, 'I already have an account');
  await expect(chats.or(form).first()).toBeVisible({ timeout: 60_000 });
  if (!(await chats.isVisible())) await restoreFrom(bob, 'Bob', words, both);
  await expect(text(bob, 'Alice').first()).toBeVisible({ timeout: 60_000 });
  await openTab(bob, 'You');
  await expect(text(bob, new RegExp(`@new_${tag}`)).first()).toBeVisible({ timeout: 60_000 });
});

test('a second restore with both servers finds everything', async ({ phones: { alice, bob } }) => {
  test.setTimeout(420_000);
  await start(ONE, TWO);
  await openTab(bob, 'Chats');
  // The contact list is saved up to 50 s after a change.
  await new Promise((done) => setTimeout(done, 75_000));
  emptyPhone(bob);
  await restoreFrom(bob, 'Bob', words, both);
  await expect(text(bob, 'Alice').first()).toBeVisible({ timeout: 60_000 });
  await expect.poll(() => `${names(ONE)} ${names(TWO)}`, { timeout: 60_000 }).toBe(`new_${tag} new_${tag}`);
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await text(bob, /^Send (private )?request$/).tap();
  await text(alice, 'Requests (1)').tap({ timeout: 60_000 });
  await text(alice, 'Accept').tap();
  await send(alice, `Together again ${tag}`);
  await openTab(bob, 'Chats');
  await expect(text(bob, new RegExp(`Together again ${tag}`)).first()).toBeVisible({ timeout: 60_000 });
});
