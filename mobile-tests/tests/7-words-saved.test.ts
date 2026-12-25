import { APP, expect, test, type Phone } from './support/phones';
import { adb, enterPin, fill, openTab, text } from './support/haydn';
import { readWords } from './support/restore';

// Needs Alice's account, whose words were never confirmed. Afterwards her phone doesn't show them any more.
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const password = 'correct horse battery';

async function find(phone: Phone, label: string | RegExp, tries = 9) {
  const row = text(phone, label).first();
  for (let i = 0; i < tries && !(await row.isVisible()); i++) await phone.screen.swipe('up');
  return row;
}

test('once the 24 words are written down, the phone forgets them and asks for them in a backup', async ({ phones: { alice } }) => {
  test.setTimeout(400_000);
  await openTab(alice, 'Chats');
  await expect(alice.screen.getByLabel('Save your recovery words')).toBeVisible();
  await openTab(alice, 'You');
  await expect(text(alice, 'Save your 24 recovery words')).toBeVisible();
  const words = await readWords(alice);
  await (await find(alice, 'I wrote down all 24 words')).tap();
  await text(alice, 'Continue').tap();
  await enterPin(alice, () => alice.screen.getByLabel('New chat').or(text(alice, 'Account')).first().isVisible());
  await openTab(alice, 'Chats');
  await expect(alice.screen.getByLabel('Save your recovery words')).not.toBeVisible();
  adb(alice, 'shell', `am force-stop ${APP}; am start -n ${APP}/.MainActivity`);
  await wait(4);
  await openTab(alice, 'You');
  await expect(text(alice, 'Save your 24 recovery words')).not.toBeVisible();
  await expect(await find(alice, 'Recovery words saved')).toBeVisible();

  // A backup file needs them now: a wrong word is refused, the right ones work.
  await (await find(alice, /^Encrypted key backup$/)).tap();
  await find(alice, 'Export .haydn-backup');
  const boxes = alice.screen.getByRole('textfield');
  const enter = async (list: string) => {
    const first = (await boxes.count()) - 3;
    for (const [i, value] of [password, password, list].entries()) {
      await fill(boxes.nth(first + i), value);
      await alice.screen.keyboard.hide();
    }
    await (await find(alice, 'Export .haydn-backup')).tap();
  };
  await enter(words.replace(/ \S+$/, ' zoo'));
  await enterPin(alice, () => text(alice, /^Check the spelling|^Couldn’t prepare the backup/).first().isVisible());
  await enter(words);
  await enterPin(alice, () => text(alice, /^save$/i).isVisible());
  await text(alice, /^save$/i).tap();
  await expect(text(alice, /saved/i).first()).toBeVisible();
});
