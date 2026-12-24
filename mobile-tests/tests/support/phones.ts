import { execFileSync } from 'node:child_process';
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { test as base, expect } from '@mobilewright/test';
import { android } from 'mobilewright';

export const APP = 'chat.haydn.app';
export type Phone = Awaited<ReturnType<typeof android.launch>>;

// Mobilewright names an emulator after its AVD, not its adb serial.
const launch = (deviceId: string) =>
  android.launch({ deviceId, bundleId: APP, animations: 'off', actionTimeout: 15_000, expectTimeout: 30_000 });

const serials: Record<string, string> = { haydn_a: 'emulator-5570', haydn_b: 'emulator-5572', haydn_c: 'emulator-5574' };
export const serial = (phone: Phone) => serials[phone.id] ?? phone.id;

function closeApp(phone: Phone) {
  try {
    execFileSync('adb', ['-s', serial(phone), 'shell', 'am', 'force-stop', APP], { timeout: 60_000, stdio: 'ignore' });
  } catch { /* The next test reports a phone that doesn't answer. */ }
}

export function textsOn(phone: Phone) {
  try {
    const program = `mobilecli-${process.platform}-${process.arch === 'x64' ? 'amd64' : process.arch}`;
    const cli = join(__dirname, '../../node_modules/@mobilenext', program, program);
    const screen = execFileSync(cli, ['dump', 'ui', '--device', phone.id], { encoding: 'utf8', timeout: 20_000, stdio: 'pipe' });
    return [...screen.matchAll(/"(?:text|label)": *"([^"]+)"/g)].map((found) => found[1])
      // A failure on the screen with the recovery words must not leave them in a file.
      .map((line) => line.replace(/^(Word \d+), \w+/, '$1').replace(/([a-z]{3,8}\s+){11,}[a-z]{3,8}/, '(words)')).join('\n');
  } catch (e) {
    return String(e);
  }
}

/** `alice` and `bob` are two separate phones, connected once and shared by the tests in a file. */
export const test = base.extend<{ failureShots: void }, { phones: { alice: Phone; bob: Phone } }>({
  phones: [async ({}, use) => {
    // Alice's connection starts the mobilecli server, so it has to close last.
    const alice = await launch('haydn_a');
    try {
      const bob = await launch('haydn_b');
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
      // Haydn hides some screens from screenshots, so the texts are kept too.
      const body = await phone.screen.screenshot().catch(() => null);
      if (body) writeFileSync(testInfo.outputPath(`${name}.png`), body);
      writeFileSync(testInfo.outputPath(`${name}.txt`), textsOn(phone));
    }
    // A call that a failed test leaves open keeps both emulators so busy that they stop answering.
    for (const phone of Object.values(phones)) closeApp(phone);
  }, { auto: true }],
});

export { expect };
