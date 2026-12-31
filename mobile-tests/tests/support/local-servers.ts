import { execFileSync, spawn } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { connect } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { expect, type Phone } from './phones';
import { adb } from './haydn';

const bin = process.env.HAYDN_BIN ?? join(__dirname, '../../../../haydn-nodes/target/release');
export const address = (port: number) => `http://127.0.0.1:${port}`;

const listening = (port: number) => new Promise<boolean>((done) => {
  const socket = connect(port, '127.0.0.1', () => { socket.destroy(); done(true); }).on('error', () => done(false));
});

/**
 * Servers of a test's own, which pass requests on to each other. Phones reach them through `adb reverse`, so a phone can
 * be cut off from one of them, and a server has the same address for phones and for other servers.
 */
export function localServers(name: string) {
  // Made with the first server, because listing the tests runs this too.
  let folder = '';
  const data = () => folder ||= mkdtempSync(join(tmpdir(), `haydn-${name}-`));
  const running = new Map<number, number>();
  // The test tool now and then drops these routes, so they are set again every second.
  const routes = new Map<Phone, Map<number, number>>();
  const route = (phone: Phone, port: number, to: number) => adb(phone, 'reverse', `tcp:${port}`, `tcp:${to}`);
  let keepRoutes: NodeJS.Timeout | undefined;
  const keep = () => keepRoutes ??= setInterval(() => {
    for (const [phone, ports] of routes) for (const [port, to] of ports) try { route(phone, port, to); } catch { /* Next second. */ }
  }, 1_000);

  const stop = async (port: number) => {
    const pid = running.get(port);
    if (!pid) return;
    try { process.kill(pid); } catch { /* It has ended by itself. */ }
    await expect.poll(() => listening(port), { timeout: 10_000 }).toBe(false);
    running.delete(port);
  };
  return {
    async start(port: number, ...others: number[]) {
      // Or the test would talk to somebody else's server.
      expect(await listening(port), `port ${port} is in use`).toBe(false);
      const server = spawn(join(bin, 'haydn-relay'), [
        '--listen', `127.0.0.1:${port}`, '--public-origin', `127.0.0.1:${port}`, '--data-dir', join(data(), `${port}`), '--operator', `Haydn-Test-${port}`,
      ], { env: { ...process.env, HAYDN_OHTTP_ALLOWED_TARGETS: others.map(address).join(',') }, stdio: 'ignore', detached: true });
      server.unref();
      running.set(port, server.pid!);
      await expect.poll(() => listening(port), { timeout: 20_000 }).toBe(true);
    },
    stop,
    /** [to] is another port of this computer, for a program in between. */
    allow(phone: Phone, port: number, to = port) {
      routes.set(phone, (routes.get(phone) ?? new Map()).set(port, to));
      route(phone, port, to);
      keep();
    },
    cutOff(phone: Phone, port: number) {
      routes.get(phone)?.delete(port);
      if (adb(phone, 'reverse', '--list').includes(`tcp:${port} `)) adb(phone, 'reverse', '--remove', `tcp:${port}`);
    },
    /** Reads or, while the server is stopped, changes a server's database. */
    ask: (port: number, question: string, database = 'haydn_relay_meta.sqlite') =>
      execFileSync('sqlite3', [join(data(), `${port}`, database), question], { encoding: 'utf8' }).trim(),
    async stopAll() {
      clearInterval(keepRoutes);
      for (const [phone, ports] of routes) for (const port of ports.keys()) try { adb(phone, 'reverse', '--remove', `tcp:${port}`); } catch { /* Gone already. */ }
      routes.clear();
      // Those of the next test need these ports, so one that hangs must not keep the others.
      const stopped = await Promise.allSettled([...running.keys()].map(stop));
      for (const one of stopped) if (one.status === 'rejected') throw one.reason;
      // To look into them after a failure.
      if (folder && process.env.HAYDN_KEEP_SERVERS) console.log(`The servers' data is kept in ${folder}`);
      else if (folder) rmSync(folder, { recursive: true, force: true });
    },
  };
}
