import { execFileSync } from 'node:child_process';
import { join } from 'node:path';
import { expect, test, type Phone } from './support/phones';
import { adb, fill, openChat, openTab, text } from './support/haydn';

// Needs the private chat from 1-chat.test.ts.
type Node = { text: string; 'content-desc': string; visible: boolean; rect: { x: number; y: number; width: number; height: number }; children?: Node[] };
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));

function screen(phone: Phone): Node[] {
  const program = `mobilecli-${process.platform}-${process.arch === 'x64' ? 'amd64' : process.arch}`;
  const cli = join(__dirname, '../node_modules/@mobilenext', program, program);
  const all: Node[] = [];
  const add = (node: Node) => { all.push(node); node.children?.forEach(add); };
  JSON.parse(JSON.parse(execFileSync(cli, ['dump', 'ui', '--device', phone.id, '--format', 'raw'], { encoding: 'utf8', timeout: 20_000 })).data.rawData).hierarchy.forEach(add);
  return all;
}

/** Where the keyboard starts, in pixels from the top, or the end of the screen. */
function keyboardTop(phone: Phone) {
  const shown = /mInputShown=true/.test(adb(phone, 'shell', 'dumpsys input_method | grep mInputShown'));
  const height = Number(/(\d+)\s*$/.exec(adb(phone, 'shell', 'wm size').trim())![1]);
  const frame = /type=ime frame=\[\d+,(\d+)\]/.exec(adb(phone, 'shell', 'dumpsys window | grep "type=ime frame" || true')) ??
    // Before Android 11.
    /SkRegion\(\(\d+,(\d+)/.exec(adb(phone, 'shell', 'dumpsys window InputMethod | grep "touchable region" || true'));
  return shown && frame ? Number(frame[1]) : height;
}

test('GIFs can be seen while the keyboard is open', async ({ phones: { alice } }) => {
  test.setTimeout(180_000);
  const seen = (when: string) => {
    const end = keyboardTop(alice);
    const gifs = screen(alice).filter((n) => /^Favorite GIF|^Remove favorite/.test(n['content-desc'] ?? '') && n.rect.height > 0 && n.rect.y + n.rect.height / 2 < end);
    const search = screen(alice).find((n) => /^Search GIFs/.test(n['content-desc'] ?? ''));
    console.log(`GIF sheet ${when}: ${gifs.length} seen, search at ${JSON.stringify(search?.rect)}, keyboard from ${end}`);
    return gifs.length;
  };
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  await alice.screen.getByRole('textfield').last().tap();
  await wait(2);
  await alice.screen.getByLabel('GIFs').tap();
  await expect(alice.screen.getByLabel('Search GIFs').first()).toBeVisible();
  await wait(5);
  const afterTyping = seen('opened while typing');
  await alice.screen.getByLabel('Search GIFs').first().tap();
  await wait(3);
  const inSearch = seen('with the search field open');
  await fill(alice.screen.getByRole('textfield').last(), 'cat');
  await wait(5);
  const found = seen('after searching');
  expect(Math.min(afterTyping, inSearch, found)).toBeGreaterThan(0);
  await alice.screen.keyboard.hide();
  adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
});

test('the GIF sheet is not half behind a keyboard that comes back while it opens', async ({ phones: { alice } }) => {
  test.setTimeout(180_000);
  await openTab(alice, 'Chats');
  await openChat(alice, 'Bob');
  for (let i = 0; i < 6; i++) {
    await alice.screen.getByRole('textfield').last().tap();
    await wait(1);
    await alice.screen.getByLabel('Attach photo or file').tap();
    await wait(1);
    // Closing that sheet brings the keyboard back.
    adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
    // On a busy phone the first one only closes the keyboard.
    if (await alice.screen.getByLabel('Close sheet').isVisible()) adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
    await wait(i * 0.15);
    await alice.screen.getByLabel('GIFs').tap();
    await wait(3);
    const search = screen(alice).find((n) => /^Search GIFs/.test(n['content-desc'] ?? ''))!;
    const end = keyboardTop(alice);
    console.log(`GIF sheet, try ${i + 1}: 1 seen at ${search.rect.y}, keyboard from ${end}`);
    expect(search.rect.height).toBeGreaterThanOrEqual(140);
    if (end < 2_000) expect(search.rect.y).toBeLessThan(600);
    if (end < 2_000) { await alice.screen.keyboard.hide(); await wait(1); }
    // From its full height, the first one only takes it to the half.
    for (let n = 0; n < 3 && (await alice.screen.getByLabel('Search GIFs').first().isVisible()); n++) {
      adb(alice, 'shell', 'input keyevent KEYCODE_BACK');
      await wait(1.5);
    }
  }
});
