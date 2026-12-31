import { expect, test, type Phone } from './support/phones';
import { createAccount, field, fill, openChat, openTab, servers, startOver, text } from './support/haydn';
import { talk } from './support/quilibrium';

/*
 * Two servers of the same operator keep the usernames. While one of them is down, the other one's answer is enough, so somebody
 * can still be found. Needs `set.sh https`, whose list says who runs which server. Empties both phones.
 */
test.skip(!process.env.HAYDN_LOCAL_HTTPS, 'needs `set.sh https`');
test.describe.configure({ mode: 'serial' });
const tag = Date.now().toString(36).slice(-5);
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

async function publish(phone: Phone, name: string) {
  await openTab(phone, 'You');
  await text(phone, 'Username').first().tap();
  await fill(phone.screen.getByRole('textfield').last(), name);
  await phone.screen.keyboard.hide();
  await text(phone, /^Publish/).last().tap();
  await expect(text(phone, `Active: @${name}`).first()).toBeVisible({ timeout: 60_000 });
  for (const port of [8787, 8791]) await expect.poll(async () => (await fetch(`https://127.0.0.1:${port}/v1/handles/${name}`)).status, { timeout: 60_000 }).toBe(200);
  await openTab(phone, 'Chats');
}

test.afterAll(() => servers('servers'));

for (const down of ['relay2', 'relay']) {
  test(`somebody can be found by username while ${down} is down`, async ({ phones: { alice, bob } }) => {
    test.setTimeout(480_000);
    const name = `bob_${down.length}_${tag}`;
    await startOver(alice, bob);
    await createAccount(alice, 'Alice');
    await createAccount(bob, 'Bob');
    await publish(bob, name);
    servers('stop', down);
    try {
      await wait(3);
      await alice.screen.getByLabel('New chat').tap();
      await text(alice, 'Join').first().tap();
      await fill(field(alice), `@${name}`);
      await alice.screen.keyboard.hide();
      const began = Date.now();
      await text(alice, `Send request to @${name}`).tap();
      await expect(alice.screen.getByLabel('New chat')).toBeVisible({ timeout: 60_000 });
      console.log(`${down} down: the request went out after ${Date.now() - began} ms`);
      await expect(text(bob, /^(Requests \(1\)|1 contact request)$/).first()).toBeVisible({ timeout: 90_000 });
    } finally {
      servers('servers');
    }
    await wait(5);
    await text(bob, /^(Requests \(1\)|1 contact request)$/).first().tap();
    await text(bob, 'Accept').tap();
    await openTab(alice, 'Chats');
    await openChat(alice, 'Bob');
    await talk(alice, bob, `Found ${tag}`, 90_000);
    await talk(bob, alice, `Hello ${tag}`, 60_000);
  });
}
