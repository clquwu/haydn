import { APP, expect, type Phone } from './phones';
import { adb, enterPin, field, fill, openTab, text } from './haydn';

/** Reads the 24 words in the settings, as their owner would. */
export async function readWords(phone: Phone) {
  await openTab(phone, 'You');
  const row = text(phone, /24 recovery words|Recovery words saved/).first();
  for (let i = 0; i < 5 && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  // A tap misses while the list is still moving.
  const inHaydn = () => adb(phone, 'shell', 'dumpsys window | grep mCurrentFocus').includes('MainActivity');
  await expect.poll(async () => {
    if (!inHaydn() || await text(phone, 'Reveal all').isVisible()) return true;
    await row.tap();
    await new Promise((done) => setTimeout(done, 1_500));
    return false;
  }, { timeout: 20_000 }).toBe(true);
  await enterPin(phone, () => text(phone, 'Reveal all').isVisible());
  await text(phone, 'Reveal all').tap();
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

/** What a lost phone leaves: Haydn is empty and nothing of the account is on it. */
export function emptyPhone(phone: Phone) {
  adb(phone, 'shell', 'pm', 'clear', APP);
  for (const p of ['POST_NOTIFICATIONS', 'RECORD_AUDIO', 'CAMERA']) adb(phone, 'shell', 'pm', 'grant', APP, `android.permission.${p}`);
}

export async function restoreFrom(phone: Phone, name: string, words: string, relays: string, cutOff = false, removeOthers = true,
  { open = true, until }: { open?: boolean; until?: RegExp } = {}) {
  if (open) await phone.launchApp(APP);
  await fill(field(phone, 0), name);
  // On an emulator that has just started, the keyboard can come only after it was hidden, and then it covers the button.
  await expect.poll(async () => {
    await phone.screen.keyboard.hide();
    return text(phone, 'Restore with 24 words or a backup file').isVisible();
  }, { timeout: 30_000 }).toBe(true);
  await text(phone, 'Restore with 24 words or a backup file').tap();
  await fill(field(phone, 1), words);
  await phone.screen.keyboard.hide();
  if (!removeOthers) {
    await text(phone, 'Remove all other devices').scrollIntoViewIfNeeded();
    await text(phone, 'Remove all other devices').tap();
    await expect(text(phone, /^Your contacts keep writing to your old phone/)).toBeVisible();
  }
  // Until the section has opened, the last field is the one with the words. A tap right after scrolling can get lost.
  await expect.poll(async () => {
    const opened = () => text(phone, 'Server addresses (comma-separated)').count();
    if (await opened()) return true;
    await text(phone, 'Advanced network settings').scrollIntoViewIfNeeded();
    await text(phone, 'Advanced network settings').tap();
    for (let i = 0; i < 6 && !(await opened()); i++) await new Promise((next) => setTimeout(next, 500));
    return await opened() > 0;
  }, { timeout: 30_000 }).toBe(true);
  await phone.screen.getByRole('textfield').last().scrollIntoViewIfNeeded();
  await fill(phone.screen.getByRole('textfield').last(), relays);
  await phone.screen.keyboard.hide();
  await text(phone, 'Restore Haydn account').scrollIntoViewIfNeeded();
  await text(phone, 'Restore Haydn account').tap();
  if (cutOff) {
    // Right after the PIN, while the servers are being asked.
    await expect.poll(() => adb(phone, 'shell', 'dumpsys window | grep mCurrentFocus'), { timeout: 30_000 }).toMatch(/ConfirmLock|ConfirmDeviceCredential|BiometricPrompt|Credential/);
    adb(phone, 'shell', 'input text 1234; input keyevent KEYCODE_ENTER; sleep 1');
    adb(phone, 'shell', 'am', 'force-stop', APP);
    return;
  }
  // An opened invite comes up right away and covers the chats.
  await enterPin(phone, () => (until ? text(phone, until).first() : phone.screen.getByLabel('New chat')).isVisible());
}

function collectWords(nodes: any[], found: Record<string, string>) {
  for (const node of nodes) {
    const match = /^Word (\d+), (\w+)\. Tap to hide/.exec(node.label ?? '');
    if (match) found[match[1]] = match[2];
    collectWords(node.children ?? [], found);
  }
}
