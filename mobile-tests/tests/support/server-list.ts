import { execFileSync } from 'node:child_process';
import { createSign } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { APP, serial, type Phone } from './phones';

/** A folder with made-up test keys, whose public halves the app was built with (`haydn.listKeys`). a.key and c.key sign. */
export const listKeys = process.env.HAYDN_LIST_KEYS ?? '';

/** [job]: 'keeps', 'passes_on' or 'both'. Without it, a server of somebody else only passes requests on. */
export interface Listed { address: string; operator: string; known: boolean; job?: string }

/** The app opens with this list, as if it had just fetched it. Before the account exists, or its servers count as entered by hand. */
export async function useList(phone: Phone, version: number, servers: Listed[]) {
  await phone.terminateApp(APP);
  const list = Buffer.from(JSON.stringify({
    version, made_at_ms: Date.now(), servers: servers.map((one) => ({ ...one, identity: '0a'.repeat(32) })),
  }));
  const signatures = ['a', 'c'].map((name) =>
    createSign('sha256').update('haydn-list-release-v1\n').update(list).sign(readFileSync(join(listKeys, `${name}.key`)), 'base64'));
  const file = JSON.stringify({ list: list.toString('base64'), signatures }).replaceAll('"', '&quot;');
  const saved = `<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map><string name="list">${file}</string><long name="checked_at_ms" value="${Date.now()}" /></map>`;
  execFileSync('adb', ['-s', serial(phone), 'shell', `run-as ${APP} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/haydn_server_list.xml'`], { input: saved });
  await phone.launchApp(APP);
}
