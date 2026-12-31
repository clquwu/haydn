import { execFileSync } from 'node:child_process';
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { test as base, expect } from '@mobilewright/test';
import { android } from 'mobilewright';
import { unlock } from './haydn';

export const APP = 'chat.haydn.app';
export type Phone = Awaited<ReturnType<typeof android.launch>>;

// Mobilewright names an emulator after its AVD, not its adb serial.
export async function launch(deviceId: string) {
  const phone = await android.launch({ deviceId, bundleId: APP, animations: 'off', actionTimeout: 15_000, expectTimeout: 30_000 });
  readAgain(phone);
  return phone;
}

/**
 * While a screen changes all the time, as in a voice channel, Android sometimes gives Mobilewright only half of it. Its second way
 * to read the screen can't work then, because the first one still holds the connection. Reading once more is enough. Other
 * failures count as always.
 */
function readAgain(phone: Phone) {
  const { driver } = phone;
  const read = driver.getViewHierarchy.bind(driver);
  driver.getViewHierarchy = async () => {
    for (let n = 1; ; n++) {
      try {
        return await read();
      } catch (e) {
        if (n === 4 || !/failed to dump UI/.test(String(e))) throw e;
        console.log(`The screen of ${phone.id} could not be read, try ${n}`);
        await new Promise((done) => setTimeout(done, 500));
      }
    }
  };
}

const AVD = process.env.HAYDN_PHONE_A || 'haydn_a';
/**
 * The first phone can be another one, for example with an older Android, which Mobilewright names after its serial. Only asked
 * when a test starts it: the tests are also listed while no phone is on.
 */
function firstPhone() {
  if (!process.env.HAYDN_PHONE_A) return AVD;
  const name = execFileSync('adb', ['-s', 'emulator-5570', 'shell', 'getprop ro.boot.qemu.avd_name'], { encoding: 'utf8', timeout: 20_000 }).trim();
  return name === AVD ? AVD : 'emulator-5570';
}
const serials: Record<string, string> = { [AVD]: 'emulator-5570', haydn_b: 'emulator-5572', haydn_c: 'emulator-5574' };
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

function eventsOn(phone: Phone) {
  try {
    return execFileSync('adb', ['-s', serial(phone), 'logcat', '-b', 'events', '-d', '-t', '4000'], { encoding: 'utf8', timeout: 20_000, stdio: 'pipe' })
      .split('\n').filter((line) => line.includes(APP)).slice(-400).join('\n');
  } catch (e) {
    return String(e);
  }
}

export function appLogOn(phone: Phone) {
  const ask = (...command: string[]) => {
    try {
      return execFileSync('adb', ['-s', serial(phone), ...command], { encoding: 'utf8', timeout: 20_000, stdio: 'pipe', maxBuffer: 64 * 1024 * 1024 });
    } catch (e) {
      return String(e);
    }
  };
  const lines = ask('logcat', '-d', '-t', '8000').split('\n').filter((line) => /Haydn|AndroidRuntime|NetworkMonitor|ConnectivityService/.test(line));
  return `${ask('shell', 'ping -c 1 -W 2 10.0.2.2')}\n${lines.slice(-600).join('\n')}`;
}

/** `alice` and `bob` are two separate phones, connected once and shared by the tests in a file. */
export const test = base.extend<{ failureShots: void }, { phones: { alice: Phone; bob: Phone } }>({
  phones: [async ({}, use) => {
    // Alice's connection starts the mobilecli server, so it has to close last.
    const alice = await launch(firstPhone());
    try {
      const bob = await launch('haydn_b');
      try {
        // Some things are only tested on Bob's phone. Swapped, they are tested on the first one too.
        await use(process.env.HAYDN_SWAP ? { alice: bob, bob: alice } : { alice, bob });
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
      // When alerts came and went, and which app was in front.
      writeFileSync(testInfo.outputPath(`${name}.events.txt`), eventsOn(phone));
      // What Haydn wrote, and whether anything still got out of this emulator.
      writeFileSync(testInfo.outputPath(`${name}.log.txt`), appLogOn(phone));
    }
    // A call that a failed test leaves open keeps both emulators so busy that they stop answering.
    for (const phone of Object.values(phones)) closeApp(phone);
    // And a phone that stays locked would fail everything after it.
    for (const phone of Object.values(phones)) await unlock(phone).catch(() => {});
  }, { auto: true }],
});

export { expect };
