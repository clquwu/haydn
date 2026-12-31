import { talks } from './support/calls';
import { expect, test, type Phone } from './support/phones';
import { adb, openChat } from './support/haydn';
import { forgetLog } from './support/quilibrium';

/*
 * A server for calls sees the IP address, so it must not learn the account of the chat. The app's test build writes down who
 * signs what, see 9-who-is-asked.test.ts. Needs the chat between Alice and Bob from 1-chat.test.ts.
 */
const signers = (phone: Phone) => [...new Set(adb(phone, 'logcat', '-d', '-s', 'HaydnWho:*').toString().split('\n')
  .filter((line) => /GET \/v1\/turn\/credentials signed by /.test(line)).map((line) => line.split(' signed by ')[1].trim()))];

test('a private chat asks for call servers with an account that is only for that', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
  [alice, bob].forEach(forgetLog);
  for (const kind of ['first', 'second']) {
    const began = Date.now();
    await alice.screen.getByLabel('Audio call').tap();
    await bob.screen.getByLabel('Answer with audio').tap();
    await talks(alice);
    await talks(bob);
    console.log(`${kind} call talks after ${Date.now() - began} ms`);
    await alice.screen.getByLabel('End call').tap();
    for (const phone of [alice, bob]) await expect(phone.screen.getByLabel('Attach photo or file')).toBeVisible();
  }
  for (const phone of [alice, bob]) expect(signers(phone)).toEqual(['calls']);
});
