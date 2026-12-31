import { execFileSync } from 'node:child_process';
import { existsSync, readdirSync, rmSync } from 'node:fs';
import { join } from 'node:path';

const RELAYS = ['relay-data', 'relay2-data'].map((name) => join(__dirname, '../../.run', name));

/** The encrypted files on each of the two local servers, by name. */
export const filesOnServers = () => RELAYS.map((relay) => {
  const all = join(relay, 'files');
  if (!existsSync(all)) return [];
  return readdirSync(all, { withFileTypes: true }).filter((one) => one.isDirectory()).flatMap((one) => readdirSync(join(all, one.name))).filter((name) => /^[0-9a-f]{64}$/.test(name));
});

/** As after a broken disk: the server knows nothing of these files any more. */
export function lose(names: string[]) {
  const list = names.map((name) => `'${name}'`).join(',');
  for (const relay of RELAYS) {
    for (const name of names) rmSync(join(relay, 'files', name.slice(0, 2), name), { force: true });
    execFileSync('sqlite3', ['-cmd', '.timeout 10000', join(relay, 'haydn_relay_meta.sqlite'), `DELETE FROM files WHERE object_id IN (${list})`], { stdio: 'pipe' });
  }
}
