import { expect, test, type Phone } from './support/phones';
import { openChat, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts, and `turnserver` (brew install coturn).
const timer = /^\d\d:\d\d$/;

async function call(from: Phone, to: Phone, kind: 'Audio' | 'Video') {
  await from.screen.getByLabel(`${kind} call`).tap();
  await expect(text(to, 'Incoming call')).toBeVisible();
  await to.screen.getByLabel(`Answer with ${kind.toLowerCase()}`).tap();
  // The timer only starts once media can flow between the phones.
  await expect(text(from, timer)).toBeVisible();
  await expect(text(to, timer)).toBeVisible();
}

async function hangUp(from: Phone, to: Phone) {
  await from.screen.getByLabel('End call').tap();
  await expect(to.screen.getByLabel('Attach photo or file')).toBeVisible();
  await expect(from.screen.getByLabel('Attach photo or file')).toBeVisible();
}

test.beforeEach(async ({ phones: { alice, bob } }) => {
  await openChat(alice, 'Bob');
  await openChat(bob, 'Alice');
});

test('a video call connects with IP addresses hidden', async ({ phones: { alice, bob } }) => {
  await call(bob, alice, 'Video');
  await expect(text(alice, /Call server required/)).toBeVisible();
  await alice.screen.getByLabel('Mute microphone').tap();
  await expect(alice.screen.getByLabel('Unmute microphone')).toBeVisible();
  await hangUp(alice, bob);
});

test('a declined call ends on both phones', async ({ phones: { alice, bob } }) => {
  await alice.screen.getByLabel('Audio call').tap();
  await expect(text(bob, 'Incoming call')).toBeVisible();
  await bob.screen.getByLabel('Decline call').tap();
  await expect(alice.screen.getByLabel('Attach photo or file')).toBeVisible();
});

test('seven audio calls in a row all connect', async ({ phones: { alice, bob } }) => {
  test.setTimeout(150_000);
  // The relay issues six call credentials per account every ten minutes, so the app has to reuse them.
  for (let i = 0; i < 7; i++) {
    await call(alice, bob, 'Audio');
    await hangUp(alice, bob);
  }
});
