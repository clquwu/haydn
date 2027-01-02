// Without the file records-soon: a new contact must not reach the servers at once.
import { APP, expect, test } from './support/phones';
import { adb, rowInSheet, settingsRow, text } from './support/haydn';
import { open } from './support/quilibrium';

test('the settings say when the contact list was saved, and nothing that alarms', async ({ phones: { alice } }) => {
  adb(alice, 'shell', `am force-stop ${APP}`);
  adb(alice, 'shell', `run-as ${APP} rm -f files/records-soon`);
  try {
    open(alice);
    await (await settingsRow(alice, /key backup/i)).tap();
    await rowInSheet(alice, 'Sync contact list now');
    const saved = text(alice, /^Last saved: /);
    for (let i = 0; i < 4 && !(await saved.isVisible()); i++) {
      await new Promise((r) => setTimeout(r, 1_000));
      if (!(await saved.isVisible())) await alice.screen.swipe('up');
    }
    await expect(saved).toBeVisible({ timeout: 60_000 });
    await expect(text(alice, /aren’t saved on a server yet/)).toHaveCount(0);
  } finally {
    adb(alice, 'shell', `run-as ${APP} touch files/records-soon`);
  }
});
