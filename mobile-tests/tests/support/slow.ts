import { execFileSync } from 'node:child_process';
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { textsOn, type Phone } from './phones';
import { adb } from './haydn';

/** A message that takes longer than this leaves its logs behind, also when the test passes. */
const SLOW_MS = 5_000;
const folder = process.env.HAYDN_SLOW_LOGS ?? join(__dirname, '../../.run/slow');

const on = (phone: Phone, ...args: string[]) => {
  try { return adb(phone, ...args).toString(); } catch (e) { return `NO ANSWER ${e}`; }
};

/** Keeps what says where the time went, if `ms` was slow: when Android began to start the app, what Haydn did, and how busy the Mac was. */
export function keepIfSlow(name: string, ms: number, phones: Record<string, Phone>) {
  if (ms <= SLOW_MS) return;
  mkdirSync(folder, { recursive: true });
  const busy = execFileSync('sh', ['-c', 'uptime; ps ax -o %cpu,etime,command -r | head -8 | cut -c1-150']).toString();
  const file = `${new Date().toTimeString().slice(0, 8).replaceAll(':', '')}-${name.replace(/[^\w]+/g, '-').slice(0, 50)}`;
  for (const [who, phone] of Object.entries(phones)) {
    const log = on(phone, 'logcat', '-d', '-b', 'main,system,events,crash', '-v', 'epoch', '-t', '12000').split('\n')
      .filter((line) => /Haydn|AndroidRuntime|NetworkMonitor|ConnectivityService|chat\.haydn|am_proc|ANR/.test(line));
    writeFileSync(join(folder, `${file}-${who}.txt`),
      `${name}: ${ms} ms\n${busy}\nclock ${on(phone, 'shell', 'date +%s; uptime')}${on(phone, 'shell', 'ping -c 1 -W 2 10.0.2.2')}\n${log.join('\n')}\n\n${textsOn(phone)}`);
  }
  console.log(`SLOW ${name}: ${ms} ms, logs in ${file}-*.txt`);
}
