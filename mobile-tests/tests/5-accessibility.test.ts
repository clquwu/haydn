import { execFileSync } from 'node:child_process';
import { join } from 'node:path';
import { expect, test, type Phone } from './support/phones';
import { adb, openChannel, openChat, openTab, send, text } from './support/haydn';

// Needs the chat from 1-chat.test.ts and the Space from 4-groups-spaces.test.ts. Android tells what a screen reader is given:
// everything that can be tapped needs words, and has to be 48 dp high and wide.
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
type Node = { class: string; 'resource-id'?: string; text: string; hint: string; 'content-desc': string; clickable: boolean; visible: boolean;
  rect: { x: number; y: number; width: number; height: number }; children?: Node[] };

function screen(phone: Phone): Node[] {
  const program = `mobilecli-${process.platform}-${process.arch === 'x64' ? 'amd64' : process.arch}`;
  const cli = join(__dirname, '../node_modules/@mobilenext', program, program);
  const answer = JSON.parse(execFileSync(cli, ['dump', 'ui', '--device', phone.id, '--format', 'raw'], { encoding: 'utf8', timeout: 20_000 }));
  return JSON.parse(answer.data.rawData).hierarchy;
}

const wordsIn = (node: Node): string =>
  [node.text, node['content-desc'], node.hint, ...(node.children ?? []).map(wordsIn)].filter(Boolean).join(' ').trim();

/** What is wrong with the screen as it is now. */
function problems(phone: Phone, name: string): string[] {
  const density = Number(/(\d+)\s*$/.exec(adb(phone, 'shell', 'wm density').trim())![1]) / 160;
  const found: string[] = [];
  const all: Node[] = [];
  const add = (node: Node) => { all.push(node); node.children?.forEach(add); };
  const look = (node: Node, around: Node[]) => {
    // Android 15 also lists its own buttons at the bottom.
    if (node['resource-id']?.startsWith('com.android.')) return;
    const { x, y, width, height } = node.rect;
    if (node.clickable && node.visible && width > 0 && height > 0) {
      const words = wordsIn(node);
      // It can be half out of the list or the strip that it is in, and is then only as large as what is seen of it.
      const cut = around.some(({ rect: r }) => (r.height > 300 * density && (y <= r.y || y + height >= r.y + r.height)) ||
        (r.width > 300 * density && (x <= r.x || x + width >= r.x + r.width) && width < 48 * density));
      if (!words) found.push(`${name}: nothing to read for ${node.class} at ${x},${y} ${width}x${height}`);
      if (!cut && (width / density < 47.5 || height / density < 47.5)) {
        // A message that is scrolled behind the bar above it is reported as if it were not cut off there. It isn't drawn or tapped there:
        // a tap on the lower edge of the call button over such a message starts the call.
        const under = name === 'chat' && y < 100 * density && all.some((n) => Math.abs(n.rect.y - y - height) <= 2 && n.rect.x < x + width && n.rect.x + n.rect.width > x);
        if (!under) found.push(`${name}: "${words.slice(0, 40)}" is ${Math.round(width / density)} x ${Math.round(height / density)} dp at ${x},${y}`);
        const below = all.filter((n) => n.clickable && Math.abs(n.rect.y - y - height) <= 2 && n.rect.x < x + width && n.rect.x + n.rect.width > x);
        for (const n of below) console.log(`Below "${words.slice(0, 40)}": "${wordsIn(n).slice(0, 40)}" ${JSON.stringify(n.rect)}`);
      }
    }
    for (const child of node.children ?? []) look(child, [...around, node]);
  };
  const nodes = screen(phone);
  nodes.forEach(add);
  for (const node of nodes) look(node, []);
  return found;
}

test('everything that can be tapped has words and is large enough', async ({ phones: { alice } }) => {
  test.setTimeout(300_000);
  const found: string[] = [];
  const check = async (name: string) => {
    // A sheet that is still sliding in is only as large as what is seen of it.
    await wait(1.5);
    for (let i = 0, before = ''; i < 10; i++) {
      const now = JSON.stringify(screen(alice));
      if (now === before) break;
      before = now;
      await wait(0.7);
    }
    let wrong = problems(alice, name);
    if (wrong.length) {
      // A message that is nearly scrolled away still gets 48 dp, taken from the button above it. Only what is wrong in two places counts.
      const what = (line: string) => line.replace(/ (is|at) [^"]*$/, '');
      adb(alice, 'shell', 'input swipe 540 1500 540 1230 600');
      await wait(1.5);
      const again = problems(alice, name).map(what);
      wrong = wrong.filter((line) => again.includes(what(line)));
    }
    for (const line of wrong) { found.push(line); console.log(`Problem ${line}`); }
  };
  const back = async () => { adb(alice, 'shell', 'input keyevent KEYCODE_BACK'); await wait(1); };

  await openTab(alice, 'Chats');
  await check('chats');
  await alice.screen.getByLabel('New chat').tap();
  await check('new chat');
  await back();
  await openChat(alice, 'Bob');
  await alice.screen.keyboard.hide();
  await check('chat');
  await alice.screen.getByLabel('Attach photo or file').tap();
  await check('attach');
  await back();
  await alice.screen.getByLabel('GIFs').tap();
  await check('GIFs');
  // The first press can close only the keyboard.
  for (let i = 0; i < 3 && !(await alice.screen.getByLabel('Chat info').isVisible()); i++) await back();
  await alice.screen.keyboard.hide();
  await alice.screen.getByLabel('Chat info').tap();
  await check('chat info');
  await back();
  await openTab(alice, 'You');
  for (let i = 1; i <= 4; i++) { await check(`settings ${i}`); await alice.screen.swipe('up'); }
  await openTab(alice, 'Spaces');
  const channels = alice.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await check('Space');
  await alice.screen.getByLabel('Space info and members').first().tap();
  await check('Space info');
  await back();
  await openChannel(alice, 'general');
  await check('channel');
  // Joined from the channel list, which stays open.
  await alice.screen.getByLabel('Show channels or swipe right').tap();
  await text(alice, 'town-hall').first().tap();
  await expect(text(alice, 'Voice connected')).toBeVisible();
  await check('voice channel');
  await alice.screen.getByLabel('Leave voice channel').tap();
  expect([...new Set(found)]).toEqual([]);
});

test('posts in a row are read out with their text and who wrote them', async ({ phones: { alice } }) => {
  test.setTimeout(120_000);
  await openTab(alice, 'Spaces');
  await openChannel(alice, 'general');
  const posts = ['first', 'second', 'third'].map((post) => `The ${post} of three ${Date.now().toString(36).slice(-4)}`);
  for (const post of posts) await send(alice, post);
  await expect(text(alice, posts[2])).toBeVisible();
  await wait(2);
  const rowOf = (nodes: Node[], post: string, row?: Node): Node | undefined => {
    for (const node of nodes) {
      const around = node.clickable ? node : row;
      const found = node.text === post ? around : rowOf(node.children ?? [], post, around);
      if (found) return found;
    }
  };
  const nodes = screen(alice);
  for (const post of posts) {
    const row = rowOf(nodes, post)!;
    // Words on the row itself take the place of everything in it.
    expect(row['content-desc'] ?? '').toBe('');
    expect(wordsIn(row).replace(post, '').trim()).toContain('Alice');
  }
});
