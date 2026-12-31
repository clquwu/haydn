import { expect, type Phone } from './phones';
import { adb, openTab, text } from './haydn';

/* How much sound a phone sends and gets. Sound has one packet size, so this doesn't depend on what the microphone hears. */
export const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

/** Bytes and packets that came in and went out over the network so far. */
function counters(phone: Phone) {
  const lines = adb(phone, 'shell', 'cat /proc/net/dev').toString().split('\n').filter((line) => /^\s*(eth|wlan|radio)\d+:/.test(line));
  const sums = [0, 1, 8, 9].map((column) => lines.reduce((sum, line) => sum + Number(line.split(':')[1].trim().split(/\s+/)[column]), 0));
  return { at: Date.now(), in: sums[0], packetsIn: sums[1], out: sums[2], packetsOut: sums[3] };
}

/** kbit and packets a second, in both directions, for each of the phones. */
export async function traffic(phones: Phone[], seconds = 20) {
  const before = phones.map(counters);
  await wait(seconds);
  return phones.map((phone, i) => {
    const now = counters(phone), then = before[i], took = (now.at - then.at) / 1_000;
    const rate = (key: 'in' | 'out' | 'packetsIn' | 'packetsOut', by = 1) => Math.round(((now[key] - then[key]) * by) / took * 10) / 10;
    return { in: rate('in', 0.008), out: rate('out', 0.008), packetsIn: rate('packetsIn'), packetsOut: rate('packetsOut') };
  });
}

export async function joinVoice(phone: Phone) {
  await openTab(phone, 'Spaces');
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await text(phone, 'town-hall').first().tap();
  await expect(phone.screen.getByLabel('Leave voice channel')).toBeVisible({ timeout: 30_000 });
}

/** Crashes in the log, also those of the WebRTC library, which Android writes down differently. */
export const crashes = (phone: Phone) => adb(phone, 'shell', 'logcat -d -s AndroidRuntime:E DEBUG:F libc:F').toString()
  .split('\n').filter((line) => /FATAL EXCEPTION|Fatal signal/.test(line)).length;
