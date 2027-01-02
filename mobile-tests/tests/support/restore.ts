import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { APP, expect, serial, type Phone } from './phones';
import { adb, allow, enterPin, field, fill, openTab, settingsRow, setupStep, skipLockStep, tapInSheet, text, useServers } from './haydn';

/** Reads the 24 words in the settings, as their owner would. */
export async function readWords(phone: Phone) {
  const row = await settingsRow(phone, /24 recovery words|Recovery words saved/);
  // A tap misses while the list is still moving.
  const inHaydn = () => adb(phone, 'shell', 'dumpsys window | grep mCurrentFocus').includes('MainActivity');
  await expect.poll(async () => {
    if (!inHaydn() || await text(phone, 'Reveal all').isVisible()) return true;
    await row.tap();
    await new Promise((done) => setTimeout(done, 1_500));
    return false;
  }, { timeout: 20_000 }).toBe(true);
  await enterPin(phone, () => text(phone, 'Reveal all').isVisible());
  await expect.poll(async () => {
    if (await text(phone, 'Hide all').isVisible()) return true;
    await text(phone, 'Reveal all').tap({ timeout: 2_000 }).catch(() => {});
    await new Promise((done) => setTimeout(done, 500));
    return text(phone, 'Hide all').isVisible();
  }, { timeout: 15_000 }).toBe(true);
  const found: Record<string, string> = {};
  for (let i = 0; i < 4 && Object.keys(found).length < 24; i++) {
    if (i > 0) await phone.screen.swipe('up');
    collectWords(await phone.screen.viewTree(), found);
  }
  const words = Array.from({ length: 24 }, (_, i) => found[i + 1]);
  // Without them the account would be gone for good.
  expect(words.filter(Boolean)).toHaveLength(24);
  return words.join(' ');
}

/** Otherwise the message backup only runs every 4 to 8 hours, after the very first messages. */
export async function backUp(phone: Phone) {
  await openTab(phone, 'You');
  await tapInSheet(phone, text(phone, 'Back up messages now'));
  await expect(text(phone, /^Backed up \d+ new message|^Message backup is up to date/)).toBeVisible({ timeout: 40_000 });
}

/**
 * What a lost phone leaves: Haydn is empty and nothing of the account is on it. What Haydn otherwise does hours after the setup,
 * like opening Spaces from a backup, the test build then does `soon`.
 */
export function emptyPhone(phone: Phone, soon = true) {
  adb(phone, 'shell', 'pm', 'clear', APP);
  if (soon) adb(phone, 'shell', `run-as ${APP} sh -c 'mkdir -p files; touch files/records-soon'`);
  // The signed list of servers, which a real app comes with. Only with tests over https.
  if (process.env.HAYDN_LIST_XML) {
    execFileSync('adb', ['-s', serial(phone), 'shell', `run-as ${APP} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/haydn_server_list.xml'`], { input: readFileSync(process.env.HAYDN_LIST_XML) });
  }
  allow(phone);
}

export async function restoreFrom(phone: Phone, name: string, words: string, relays: string, cutOff = false, removeOthers = true,
  { open = true, until, by = 'I already have an account' }: { open?: boolean; until?: RegExp; by?: string } = {}) {
  if (open) await phone.launchApp(APP);
  await useServers(phone, relays);
  await setupStep(phone, by, 'Welcome back');
  await fill(phone.screen.getByRole('textfield').last(), words);
  await setupStep(phone, 'Continue', 'Almost there');
  await fill(field(phone, 0), name);
  await phone.screen.keyboard.hide();
  if (!removeOthers) {
    await text(phone, 'Remove all other devices').scrollIntoViewIfNeeded();
    await text(phone, 'Remove all other devices').tap();
    await expect(text(phone, /^Your contacts keep writing to your old phone/)).toBeVisible();
  }
  await text(phone, 'Restore Haydn account').scrollIntoViewIfNeeded();
  await text(phone, 'Restore Haydn account').tap();
  if (cutOff) {
    // While the servers are being asked.
    adb(phone, 'shell', `sleep 1; am force-stop ${APP}`);
    return;
  }
  // An opened invite comes up right away and covers the chats.
  // Whoever has the words can use them on any phone, so Haydn doesn't ask for the PIN.
  await skipLockStep(phone, until ? text(phone, until).first() : undefined);
}

function collectWords(nodes: any[], found: Record<string, string>) {
  for (const node of nodes) {
    const match = /^Word (\d+), (\w+)\. Tap to hide/.exec(node.label ?? '');
    if (match) found[match[1]] = match[2];
    collectWords(node.children ?? [], found);
  }
}
