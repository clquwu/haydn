import { execFileSync } from 'node:child_process';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { APP, expect, test } from './support/phones';
import { adb, fill, openTab, text } from './support/haydn';

// Needs an account on Bob's phone, an app built with `haydn.listKeys` (a.pub,b.pub,c.pub in HAYDN_LIST_KEYS), and a relay at
// HAYDN_LIST_SERVER that serves the folder HAYDN_RELEASES. The list itself is made with release/list.sh from haydn-nodes.
const keys = process.env.HAYDN_LIST_KEYS ?? '';
const releases = process.env.HAYDN_RELEASES ?? '';
const HERE = process.env.HAYDN_LIST_SERVER ?? 'http://10.0.2.2:8795';
const FIRST = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const OTHER = 'http://10.0.2.2:8791';
const listTool = join(__dirname, '../../../haydn-nodes/services/haydn-node/release/list.sh');

test('servers from the signed list can be added with one tap', async ({ phones: { bob } }) => {
  test.skip(!keys || !releases, 'HAYDN_LIST_KEYS and HAYDN_RELEASES are not set');
  test.setTimeout(180_000);
  mkdirSync(releases, { recursive: true });
  const file = (name: string) => join(releases, name);
  writeFileSync(file('list.json'), JSON.stringify({
    version: Math.floor(Date.now() / 1000), made_at_ms: Date.now(),
    servers: [
      { address: HERE, operator: 'Test club', country: 'France', identity: '0a'.repeat(32) },
      { address: OTHER, operator: 'Another club', country: 'Austria', identity: '0b'.repeat(32) },
    ],
  }));
  const signatures = ['a', 'c'].map((name) => {
    writeFileSync(file(`${name}.sig`), execFileSync(listTool, ['sign', file('list.json'), join(keys, `${name}.key`)]));
    return file(`${name}.sig`);
  });
  writeFileSync(file('servers.json'), execFileSync(listTool, ['join', file('list.json'), ...signatures]));

  const openServers = async () => {
    await openTab(bob, 'You');
    await text(bob, 'Server addresses').scrollIntoViewIfNeeded();
    await text(bob, 'Server addresses').first().tap();
  };
  await openServers();
  await fill(bob.screen.getByRole('textfield').last(), `${FIRST}, ${HERE}`);
  await bob.screen.keyboard.hide();
  await text(bob, 'Save servers').scrollIntoViewIfNeeded();
  await text(bob, 'Save servers').tap();
  await expect(text(bob, 'Saved')).toBeVisible({ timeout: 20_000 });

  // The list is fetched in the background when the app starts, and shown the next time the settings open.
  await bob.terminateApp(APP);
  // As if it never asked for a list: it asks once a day, and the app may have come with one.
  adb(bob, 'shell', 'run-as', APP, 'rm', '-f', 'shared_prefs/haydn_server_list.xml');
  await bob.launchApp(APP);
  await openServers();
  await text(bob, 'Other servers').scrollIntoViewIfNeeded();
  await expect(text(bob, 'Run by Another club · Austria')).toBeVisible();
  await expect(text(bob, /Not on the server list: 10\.0\.2\.2:8787\./)).toBeVisible();
  await bob.screen.getByLabel('Add 10.0.2.2:8791').scrollIntoViewIfNeeded();
  await bob.screen.getByLabel('Add 10.0.2.2:8791').tap();
  await expect(text(bob, /\(3 of 3\)/).first()).toBeVisible({ timeout: 20_000 });
  await expect(text(bob, 'Run by Another club · Austria')).not.toBeVisible();
});
