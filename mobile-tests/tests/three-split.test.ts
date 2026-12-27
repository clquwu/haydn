import { expect, type Phone } from './support/phones';
import { createAccount, enterPin, inviteLink, openActions, openTab, send, text } from './support/haydn';
import { address, localServers } from './support/local-servers';
import { emptyPhone, readWords, restoreFrom } from './support/restore';
import { startOver, test } from './support/three';

startOver();

// Alice's account is on two phones, Alice's and Carol's. Each of them reaches only one of two servers of this test's own.
const [ONE, TWO] = [8797, 8798];
const both = `${address(ONE)}, ${address(TWO)}`;
const { start, stop, allow, cutOff, stopAll } = localServers('split');
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
let words = '';

test.beforeAll(async ({ phones: { alice, bob }, carol }) => {
  await start(ONE, TWO);
  await start(TWO, ONE);
  for (const phone of [alice, bob, carol]) for (const port of [ONE, TWO]) allow(phone, port);
});
test.afterAll(stopAll);

async function backUp(phone: Phone) {
  await openTab(phone, 'You');
  const button = text(phone, 'Back up messages now');
  for (let i = 0; i < 6 && !(await button.isVisible()); i++) await phone.screen.swipe('up');
  // A tap while the page still scrolls only stops it, and one at the very edge lands on Android's own bar.
  await wait(1);
  if (((await button.boundingBox())?.y ?? 0) > 2_000) await phone.screen.swipe('up');
  await wait(1);
  await button.tap();
  await enterPin(phone, () => text(phone, /^Backed up \d+ new message|^Message backup is up to date/).isVisible());
}

test('two phones of one account write while each reaches another server', async ({ phones: { alice, bob }, carol }) => {
  test.setTimeout(600_000);
  await createAccount(alice, 'Alice', undefined, both);
  words = await readWords(alice);
  await wait(15);
  await restoreFrom(carol, 'Alice', words, both, false, false);
  await openTab(alice, 'Chats');
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  await bob.openUrl(await inviteLink(alice));
  await expect(text(bob, /^(Chat with |You’re invited)/)).toBeVisible();
  await createAccount(bob, 'Bob', { hello: 'Hi Alice' }, both);
  await text(alice, 'Requests (1)').tap({ timeout: 45_000 });
  await text(alice, 'Accept').tap();
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 45_000 });
  await openTab(carol, 'Chats');
  await carol.screen.getByLabel('New chat').tap();
  await text(carol, 'Create one-time invite').tap();
  await openTab(bob, 'Chats');
  await bob.openUrl(await inviteLink(carol));
  await text(bob, /^Send (private )?request$/).tap();
  await text(carol, 'Requests (1)').tap({ timeout: 60_000 });
  await text(carol, 'Accept').tap();
  await expect(carol.screen.getByLabel('Attach photo or file')).toBeVisible({ timeout: 45_000 });
  await send(carol, 'Second phone, both up');
  await send(alice, 'First phone, both up');
  // Until both servers have both chats.
  await wait(30);

  cutOff(alice, ONE);
  cutOff(carol, TWO);
  await send(alice, 'First phone, only the second server');
  await send(alice, 'Hidden later');
  await send(carol, 'Second phone, only the first server');
  await openTab(bob, 'Chats');
  for (const what of ['Hidden later', 'Second phone, only the first server']) {
    await expect(text(bob, new RegExp(what)).first()).toBeVisible({ timeout: 90_000 });
  }
  await openActions(alice, 'Hidden later');
  await alice.screen.getByLabel('Hide on this phone').tap();
  await expect(text(alice, 'Hidden later')).not.toBeVisible();
  for (const phone of [alice, carol]) await backUp(phone);
  allow(alice, ONE);
  allow(carol, TWO);
  await wait(75);
  for (const phone of [alice, carol]) await backUp(phone);
  await wait(20);
});

for (const [gone, left] of [[ONE, TWO], [TWO, ONE]]) {
  test(`everything comes back from ${left === TWO ? 'the second' : 'the first'} server alone`, async ({ carol }) => {
    test.setTimeout(300_000);
    emptyPhone(carol);
    await stop(gone);
    try {
      await restoreFrom(carol, 'Alice', words, both, false, false);
      await expect(text(carol, 'Bob')).toHaveCount(2, { timeout: 90_000 });
      const found: string[] = [];
      for (const n of [0, 1]) {
        await text(carol, 'Bob').nth(n).tap();
        await expect(carol.screen.getByLabel('Chat info')).toBeVisible();
        await wait(5);
        for (const what of ['First phone, both up', 'First phone, only the second server', 'Second phone, both up', 'Second phone, only the first server', 'Hidden later']) {
          if (await text(carol, what).first().isVisible()) found.push(what);
        }
        await openTab(carol, 'Chats');
      }
      expect(found.sort()).toEqual(['First phone, both up', 'First phone, only the second server', 'Second phone, both up', 'Second phone, only the first server']);
    } finally {
      await start(gone, left);
    }
    await wait(20);
  });
}
