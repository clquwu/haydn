import { sign } from 'node:crypto';
import { copyFileSync, existsSync, renameSync, writeFileSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, openChat, openTab, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts, an app on Bob's phone built with `haydn.releaseKey` and `haydn.releaseServers`, and a
// relay at that address that serves HAYDN_RELEASES, a folder made by mobile/release/release.sh with a newer version in it.
const folder = process.env.HAYDN_RELEASES ?? '';
const file = (name: string) => join(folder, name);
const installed = (phone: Phone) => Number(/versionCode=(\d+)/.exec(adb(phone, 'shell', 'dumpsys', 'package', APP))?.[1]);

async function openUpdates(bob: Phone, open = true) {
  // As if it never looked for updates before.
  adb(bob, 'shell', 'am', 'force-stop', APP);
  adb(bob, 'shell', 'run-as', APP, 'rm', '-rf', 'cache/update', 'shared_prefs/haydn_updates.xml');
  await bob.launchApp(APP);
  if (!open) return;
  await openTab(bob, 'You');
  const row = text(bob, 'App updates');
  await row.scrollIntoViewIfNeeded();
  await row.tap();
}

// Kept while a test shows the phone something else. A test that was cut off may have left it.
const KEPT = '.kept';
const keep = (name: string) => copyFileSync(file(name), file(name + KEPT));
const putBack = (name: string) => { if (existsSync(file(name + KEPT))) renameSync(file(name + KEPT), file(name)); };

/** An app that is shrunk like a release lets nobody into its files, so these tests can't start over there. */
function letsUsIn(phone: Phone) {
  try {
    adb(phone, 'shell', 'run-as', APP, 'true');
    return true;
  } catch {
    return false;
  }
}

test.beforeEach(({ phones: { bob } }) => {
  test.skip(!folder, 'HAYDN_RELEASES is not set');
  test.skip(!letsUsIn(bob), 'the app on Bob’s phone is not a debug build, or was built with haydn.shrinkDebug');
  putBack('latest.json');
  putBack(JSON.parse(Buffer.from(JSON.parse(readFileSync(file('latest.json'), 'utf8')).release, 'base64').toString()).file);
});

test('a normal build shows no linked devices', async ({ phones: { bob } }) => {
  await openTab(bob, 'You');
  await expect(text(bob, 'My card')).toBeVisible();
  for (let i = 0; i < 6; i++) { await expect(text(bob, /^Linked devices/)).not.toBeVisible(); await bob.screen.swipe('up'); }
  await expect(text(bob, 'App updates')).toBeVisible();
});

test('a release that somebody else made is ignored', async ({ phones: { bob } }) => {
  test.setTimeout(90_000);
  const real = JSON.parse(readFileSync(file('latest.json'), 'utf8'));
  const release = JSON.parse(Buffer.from(real.release, 'base64').toString());
  keep('latest.json');
  try {
    writeFileSync(file('latest.json'), JSON.stringify({ ...real, release: Buffer.from(JSON.stringify({ ...release, version_code: 99 })).toString('base64') }));
    await openUpdates(bob);
    await text(bob, 'Check for updates').tap();
    await expect(text(bob, /Couldn.t check for updates/)).toBeVisible();
  } finally {
    putBack('latest.json');
  }
});

test('an update is offered once, and again only after a few days', async ({ phones: { bob } }) => {
  test.skip(!process.env.HAYDN_RELEASE_KEY, 'HAYDN_RELEASE_KEY is not set');
  test.setTimeout(120_000);
  const real = JSON.parse(Buffer.from(JSON.parse(readFileSync(file('latest.json'), 'utf8')).release, 'base64').toString());
  const publish = (changes: object) => {
    const release = Buffer.from(JSON.stringify({ ...real, made_at_ms: Date.now() - 48 * 3_600_000, ...changes }));
    const signature = sign('sha256', Buffer.concat([Buffer.from('haydn-app-release-v1\n'), release]), readFileSync(process.env.HAYDN_RELEASE_KEY!, 'utf8'));
    writeFileSync(file('latest.json'), JSON.stringify({ release: release.toString('base64'), signature: signature.toString('base64') }));
  };
  const restart = async () => { adb(bob, 'shell', 'am', 'force-stop', APP); await bob.launchApp(APP); };
  keep('latest.json');
  try {
    publish({});
    await openUpdates(bob, false);
    await expect(text(bob, 'Update Haydn?')).toBeVisible();
    await text(bob, 'Later').tap();
    await expect(text(bob, 'Update Haydn?')).not.toBeVisible();
    await restart();
    await openTab(bob, 'You');
    await expect(text(bob, 'Update Haydn?')).not.toBeVisible();

    // Too old to stay safe. "Later" was about the release before.
    publish({ version_code: real.version_code + 1, min_version_code: real.version_code + 1 });
    adb(bob, 'shell', 'am', 'force-stop', APP);
    adb(bob, 'shell', 'run-as', APP, 'sed', '-i', '/checked_at_ms/d', 'shared_prefs/haydn_updates.xml');
    await bob.launchApp(APP);
    await expect(text(bob, 'Update needed')).toBeVisible();
    await text(bob, 'Later').tap();
  } finally {
    putBack('latest.json');
  }
});

test('an update is checked, downloaded and installed, and nothing is lost', async ({ phones: { bob } }) => {
  test.setTimeout(300_000);
  const before = installed(bob);
  const release = JSON.parse(Buffer.from(JSON.parse(readFileSync(file('latest.json'), 'utf8')).release, 'base64').toString());
  expect(before).toBeLessThan(release.version_code);
  // The daily check finds it, without asking.
  await openUpdates(bob);
  await expect(text(bob, `Version ${release.version} is available`)).toBeVisible();
  await expect(text(bob, release.notes)).toBeVisible();

  // A damaged file is thrown away.
  keep(release.file);
  const damaged = readFileSync(file(release.file));
  damaged[1000] ^= 1;
  try {
    writeFileSync(file(release.file), damaged);
    await text(bob, 'Update').tap();
    await expect(text(bob, /Couldn.t download the update/)).toBeVisible({ timeout: 90_000 });
  } finally {
    putBack(release.file);
  }

  await text(bob, 'Update').tap();
  // Android first asks whether Haydn may install apps, then whether to install this one.
  await expect(text(bob, /allowed to install unknown apps|Do you want to update|Update this app/).first()).toBeVisible({ timeout: 90_000 });
  if (await text(bob, 'Settings').isVisible()) {
    await text(bob, 'Settings').tap();
    await text(bob, 'Allow from this source').tap();
    adb(bob, 'shell', 'input', 'keyevent', 'BACK');
    await expect(text(bob, /Do you want to update|Update this app/).first()).toBeVisible();
  }
  await text(bob, 'Update').last().tap();
  await expect.poll(() => installed(bob), { timeout: 60_000 }).toBe(release.version_code);
  await bob.launchApp(APP);
  await openChat(bob, 'Alice');
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
});
