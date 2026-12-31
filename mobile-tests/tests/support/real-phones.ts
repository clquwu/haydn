import { execFileSync } from 'node:child_process';
import { test as base } from '@mobilewright/test';
import { APP, launch, textsOn, type Phone } from './phones';
import { createAccount, inviteLink, text } from './haydn';
import { RealPhone } from './real';

// See real-phone.test.ts for how to start.
const serial = process.env.HAYDN_REAL_PHONE;
/** The live servers with HAYDN_RELAY_URL. */
export const RELAYS = process.env.HAYDN_RELAY_URL ?? 'http://127.0.0.1:8787';
const FIRST = RELAYS.split(',')[0].trim();

export const test = base.extend<{ kept: void }, { phones: { alice: Phone; real: RealPhone } }>({
  phones: [async ({}, use) => {
    const alice = await launch(process.env.HAYDN_PHONE_A ?? 'haydn_a');
    try { await use({ alice, real: new RealPhone(serial!) }); } finally { await alice.close(); }
  }, { scope: 'worker', timeout: 120_000 }],
  kept: [async ({ phones }, use, info) => {
    await use();
    if (info.status === info.expectedStatus) return;
    phones.real.keep(info.outputPath('real.txt'));
    execFileSync('sh', ['-c', 'cat > "$0"', info.outputPath('alice.txt')], { input: textsOn(phones.alice) });
    phones.real.stop();
  }, { auto: true }],
});

/** The tests of a file run in order, and not at all without a real phone. */
export function onRealPhone() {
  test.describe.configure({ mode: 'serial' });
  test.skip(!serial, 'needs a real phone');
}

/** Tells the person beside the phone what to do. */
export const ask = (what: string) => console.log(`\n>>> Please, on the phone: ${what}\n`);

/** New accounts on both, and a chat between them. Alice calls the real phone Rita. */
export async function befriendRealPhone(alice: Phone, real: RealPhone) {
  await createAccount(alice, 'Alice', undefined, RELAYS);
  await alice.screen.getByLabel('New chat').tap();
  await text(alice, 'Create one-time invite').tap();
  const link = await inviteLink(alice);
  real.startOver();
  const since = Date.now();
  real.openLink(link);
  await real.see('Chat with Alice', 60);
  console.log(`Real phone: setup shown in ${Math.round((Date.now() - since) / 100) / 10} s`);
  await real.tap('Network settings');
  await real.see('Server addresses (comma-separated)');
  // The field may already have the address from the invite.
  if (!real.nodes().some((n) => n.field && n.text.includes(FIRST))) await real.type('Server addresses (comma-separated)', RELAYS, true);
  await real.hideKeyboard();
  await real.tap('Done');
  await real.tap('Create account');
  await real.type('Display name', 'Rita');
  await real.hideKeyboard();
  await real.tap('Continue');
  await real.tap('Skip');
  await real.type('Say hello', 'Hello from a real phone');
  await real.hideKeyboard();
  const tapped = Date.now();
  await real.tap('Finish & send hello');
  await text(alice, 'Requests (1)').tap({ timeout: 60_000 });
  console.log(`Real phone: account made and request seen in ${Math.round((Date.now() - tapped) / 100) / 10} s`);
  await text(alice, 'Accept').tap();
  await text(alice, /Hello from a real phone/).waitFor({ state: 'visible' });
  await real.see('Alice', 60);
}
