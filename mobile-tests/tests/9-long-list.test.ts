import { APP, expect, test, type Phone } from './support/phones';
import { adb, settingsRow, tapInSheet, text } from './support/haydn';
import { emptyPhone, readWords, restoreFrom } from './support/restore';

// Needs the chat from 1-chat.test.ts and the test-build-only contacts-extra hook in AndroidHaydnBetaController.kt.
// Note: 350 contacts (~30 KB) exercises paging across two directory pages (first is 16 KB, later ones 32-256 KB, max 4 pages), not the hard cap.
const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';
const EXTRA = 350;

test.describe.configure({ mode: 'serial' });

test.afterAll(({ phones: { alice } }) => {
  adb(alice, 'shell', `run-as ${APP} rm -f files/contacts-extra`);
});

async function collectContacts(phone: Phone): Promise<{ seen: Set<number>; sawBob: boolean }> {
  const seen = new Set<number>();
  let sawBob = false;
  let stagnant = 0;
  for (let i = 0; i < 320 && (seen.size < EXTRA || !sawBob); i++) {
    const before = seen.size;
    const beforeBob = sawBob;
    const raw = JSON.stringify(await phone.screen.viewTree());
    for (const [, n] of raw.matchAll(/Fake Contact (\d{3})/g)) {
      seen.add(Number(n));
    }
    if (/"Bob"/.test(raw)) sawBob = true;
    if (seen.size === before && sawBob === beforeBob) {
      stagnant++;
      if (stagnant >= 16) break;
    } else {
      stagnant = 0;
    }
    // Slow overlapping drag so rows aren't flung past the viewport.
    adb(phone, 'shell', 'input', 'swipe', '540', '1600', '540', '900', '600');
  }
  return { seen, sawBob };
}

test('350+ contacts save across directory pages and all come back after a 24-word restore', async ({ phones: { alice } }) => {
  test.setTimeout(900_000);
  const words = await readWords(alice);

  // Ask the debug build to add 350 made-up contacts before uploading the recovery directory.
  adb(alice, 'shell', `run-as ${APP} sh -c 'mkdir -p files; echo ${EXTRA} > files/contacts-extra'`);
  try {
    await (await settingsRow(alice, 'Encrypted key backup')).tap();
    await tapInSheet(alice, text(alice, 'Sync contact list now'));
    // Wait for the sync result (scrolling down once on smaller screens) before checking Last saved.
    let swipes = 0;
    await expect.poll(async () => {
      if (await text(alice, 'Contact sync requested.').isVisible()) return 'ok';
      if (await text(alice, /Your contact list is full\./).isVisible()) return 'full';
      if (swipes++ < 2) await alice.screen.swipe('up');
      return 'wait';
    }, { timeout: 90_000, intervals: [1_000] }).toBe('ok');
    await expect(text(alice, /Your contact list is full\./)).toHaveCount(0);
    await expect.poll(() => text(alice, /^Last saved: /).isVisible(), { timeout: 30_000, intervals: [1_000] }).toBe(true);
    await text(alice, /^Last saved: /).scrollIntoViewIfNeeded();
    await expect(text(alice, /^Last saved: /)).toBeVisible({ timeout: 30_000 });
  } finally {
    adb(alice, 'shell', `run-as ${APP} rm -f files/contacts-extra`);
  }

  emptyPhone(alice);
  await restoreFrom(alice, 'Alice', words, RELAY);

  // Scroll through all rows to find both Bob (sorts after Fake Contact 350) and all 350 made-up contacts.
  let { seen: found, sawBob } = await collectContacts(alice);
  if (!sawBob) {
    // With records-soon, Bob's chat may jump back to the top while scrolling down.
    for (let i = 0; i < 40 && !sawBob; i++) {
      adb(alice, 'shell', 'input', 'swipe', '540', '900', '540', '1600', '400');
      if (/"Bob"/.test(JSON.stringify(await alice.screen.viewTree()))) sawBob = true;
    }
  }
  console.log(`Restored ${found.size} of ${EXTRA} made-up contacts; Bob found: ${sawBob}`);
  expect(sawBob, 'Bob should come back after restore').toBe(true);
  const missing = Array.from({ length: EXTRA }, (_, i) => i + 1).filter((n) => !found.has(n));
  expect(missing, `missing contacts: ${missing.slice(0, 20).join(', ')}`).toEqual([]);
});
