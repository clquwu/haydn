import { test as base, expect } from '@mobilewright/test';
import { android } from 'mobilewright';

export const APP = 'chat.haydn.app';
export type Phone = Awaited<ReturnType<typeof android.launch>>;

// Mobilewright names an emulator after its AVD, not its adb serial.
const launch = (deviceId: string) =>
  android.launch({ deviceId, bundleId: APP, animations: 'off', actionTimeout: 15_000, expectTimeout: 30_000 });

/** `alice` and `bob` are two separate phones, connected once and shared by the tests in a file. */
export const test = base.extend<{ failureShots: void }, { phones: { alice: Phone; bob: Phone } }>({
  phones: [async ({}, use) => {
    // Alice's connection starts the mobilecli server, so it has to close last.
    const alice = await launch(process.env.HAYDN_PHONE_A ?? 'haydn_a');
    try {
      const bob = await launch(process.env.HAYDN_PHONE_B ?? 'haydn_b');
      try {
        await use({ alice, bob });
      } finally {
        await bob.close();
      }
    } finally {
      await alice.close();
    }
  }, { scope: 'worker', timeout: 120_000 }],

  failureShots: [async ({ phones }, use, testInfo) => {
    await use();
    if (testInfo.status === testInfo.expectedStatus) return;
    for (const [name, phone] of Object.entries(phones)) {
      const body = await phone.screen.screenshot().catch(() => null);
      if (body) await testInfo.attach(name, { body, contentType: 'image/png' });
    }
  }, { auto: true }],
});

export { expect };
