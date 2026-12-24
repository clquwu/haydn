import { spawnSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { closeSync, openSync, readdirSync, readFileSync, writeSync } from 'node:fs';
import { join } from 'node:path';
import { crc32 } from 'node:zlib';
import { APP, expect, test, type Phone } from './support/phones';
import { adb, fill, openChannel, openTab, send, servers, text } from './support/haydn';

// Needs the Space from 4-groups-spaces.test.ts, whose server gets very many messages written into its files.
const EACH = 100_000;
const tag = Date.now().toString(36).slice(-4);
const run = join(__dirname, '../.run');
const spaces = join(run, 'space-data/spaces');
const words = 'river stone cloud paper garden winter copper violin market lantern bridge harbor pencil meadow signal castle'.split(' ');
type Post = Record<string, unknown> & { seq: number; created_at_ms: number };

test.describe.configure({ mode: 'serial' });
test.afterAll(() => servers('servers'));

const club = () => readdirSync(spaces).find((id) => /"name":\s*"Club /.test(readFileSync(join(spaces, id, 'meta.json'), 'utf8')))!;

function posts(channel: string): Post[] {
  const found: Post[] = [];
  const dir = join(spaces, club(), 'channels', channel);
  for (const name of readdirSync(dir).filter((n) => n.startsWith('seg-')).sort()) {
    const file = readFileSync(join(dir, name));
    for (let at = 0; at + 8 <= file.length;) {
      const size = file.readUInt32BE(at);
      found.push(JSON.parse(file.subarray(at + 8, at + 8 + size).toString()));
      at += 8 + size;
    }
  }
  return found;
}

/** Puts posts after those that are there, in files of the size the server makes itself. Only while it is stopped. */
function write(channel: string, made: Iterable<Post>) {
  const dir = join(spaces, club(), 'channels', channel);
  let number = Math.max(0, ...readdirSync(dir).filter((n) => n.startsWith('seg-')).map((n) => Number(n.slice(4, 12))));
  let parts: Buffer[] = [];
  let size = 0;
  const flush = () => {
    if (!size) return;
    const file = openSync(join(dir, `seg-${String(++number).padStart(8, '0')}.log`), 'wx', 0o600);
    writeSync(file, Buffer.concat(parts));
    closeSync(file);
    parts = [];
    size = 0;
  };
  for (const post of made) {
    const body = Buffer.from(JSON.stringify(post));
    const head = Buffer.alloc(8);
    head.writeUInt32BE(body.length, 0);
    head.writeUInt32BE(crc32(body), 4);
    parts.push(head, body);
    size += 8 + body.length;
    if (size > 15 * 1024 * 1024) flush();
  }
  flush();
}

/** A post as another server's copy has it: without what proves who wrote it. */
function* copied(like: Post, channel: string, bodies: Iterable<string>, from: number): Generator<Post> {
  const { author_signature_hex: _, signed_request: __, ...rest } = like;
  let i = 0;
  for (const body of bodies) {
    i++;
    yield { ...rest, channel_id: channel, seq: from + i, created_at_ms: like.created_at_ms + i, event_id: randomBytes(16).toString('hex'),
      body, author_signature_hex: '', signature_verified: false, pinned: false, reactions: {} };
  }
}

/** Other tests can have left more Spaces. */
async function openClub(phone: Phone) {
  await openTab(phone, 'Spaces');
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await text(phone, /^Club /).first().tap();
}

async function openSpaces(phone: Phone) {
  adb(phone, 'shell', 'am', 'force-stop', APP);
  await phone.launchApp(APP);
  await openClub(phone);
}

test('a copied post without its signature says so', async ({ phones: { alice, bob } }) => {
  test.setTimeout(180_000);
  await openClub(alice);
  await openChannel(alice, 'general');
  await send(alice, `Signed ${tag}`);
  servers('stop', 'space');
  const like = posts('general').at(-1)!;
  expect(like.privacy_tier).toBe('public_signed');
  write('general', copied(like, 'general', [`Unsigned ${tag}`], like.seq));
  servers('servers');
  await openSpaces(bob);
  await openChannel(bob, 'general');
  await expect(text(bob, `Unsigned ${tag}`)).toBeVisible({ timeout: 40_000 });
  await expect(text(bob, `Signed ${tag}`)).toBeVisible();
  await expect(text(bob, 'Not signed by the author')).toHaveCount(1);
  // The person who is said to have written it is told the same.
  await openSpaces(alice);
  await openChannel(alice, 'general');
  await expect(text(alice, 'Not signed by the author')).toHaveCount(1, { timeout: 40_000 });
});

test('the search answers quickly in a Space with four channels of 100,000 messages', async ({ phones: { alice, bob } }) => {
  test.setTimeout(600_000);
  for (const name of [`big-a-${tag}`, `big-b-${tag}`, `big-c-${tag}`]) {
    const channels = alice.screen.getByLabel('Show channels or swipe right');
    if (await channels.isVisible()) await channels.tap();
    await alice.screen.getByLabel('Create channel').tap();
    await fill(alice.screen.getByRole('textfield').first(), name);
    await alice.screen.keyboard.hide();
    await text(alice, 'Create Channel').last().tap();
    await openChannel(alice, name);
    await send(alice, `Hello ${tag}`);
  }
  servers('stop', 'space');
  const channels: string[] = JSON.parse(readFileSync(join(spaces, club(), 'meta.json'), 'utf8')).manifest.channels
    .filter((c: { channel_id: string }) => readdirSync(join(spaces, club(), 'channels')).includes(c.channel_id) && posts(c.channel_id).length > 0)
    .map((c: { channel_id: string }) => c.channel_id);
  expect(channels.length).toBeGreaterThanOrEqual(4);
  for (const [n, channel] of channels.entries()) {
    const like = posts(channel).at(-1)!;
    const after = Math.max(...posts(channel).map((p) => p.seq));
    write(channel, copied(like, channel, (function* () {
      for (let i = 1; i <= EACH; i++) {
        // One word that is only once in the whole Space, near the start of the last channel.
        const rare = n === channels.length - 1 && i === 500 ? `needle${tag} ` : n === channels.length - 1 && i === EACH - 700 ? `mark${tag} ` : '';
        yield `${rare}${words[i % 16]} ${words[(i * 7 + n) % 16]} ${words[(i * i) % 13]} number${i % 5_000} of ${i}`;
      }
    })(), after));
  }
  const before = Date.now();
  servers('servers');
  const pid = readFileSync(join(run, 'space.pid'), 'utf8').trim();
  const memory = () => Math.round(Number(spawnSync('ps', ['-o', 'rss=', '-p', pid], { encoding: 'utf8' }).stdout) / 1_024);
  console.log(`${channels.length} channels, started in ${Math.round((Date.now() - before) / 1_000)} s, ${memory()} MB`);

  await openSpaces(bob);
  await openChannel(bob, 'general');
  await expect(text(bob, new RegExp(`of ${EACH}$`))).toBeVisible({ timeout: 60_000 });
  await bob.screen.getByLabel('Search channel').tap();
  for (const query of [`needle${tag}`, 'river stone', 'number4321']) {
    await fill(bob.screen.getByRole('textfield').first(), query);
    const since = Date.now();
    if (query.startsWith('needle')) await text(bob, 'Whole Space').tap();
    await expect(text(bob, new RegExp(query.split(' ')[0] + '.* of \\d+$')).first()).toBeVisible({ timeout: 20_000 });
    console.log(`"${query}" shown in ${Math.round((Date.now() - since) / 100) / 10} s, the server uses ${memory()} MB`);
  }
  // One from not long ago opens in its channel. One from 100,000 messages ago is too far back, and Haydn says so.
  for (const [n, far] of [[EACH - 700, false], [500, true]] as const) {
    if (!(await text(bob, 'Whole Space').isVisible())) {
      // A result opens its channel only from another one.
      await openChannel(bob, 'general');
      await bob.screen.getByLabel('Search channel').tap();
      await text(bob, 'Whole Space').tap();
    }
    const word = far ? `needle${tag}` : `mark${tag}`;
    await fill(bob.screen.getByRole('textfield').first(), word);
    await text(bob, new RegExp(`${word} .* of ${n}$`)).first().tap();
    await expect(text(bob, /^Message #/)).toBeVisible();
    if (far) await expect(text(bob, /^Couldn.t go to that message/)).toBeVisible({ timeout: 40_000 });
    else await expect(text(bob, new RegExp(`${word} .* of ${n}$`)).first()).toBeVisible({ timeout: 40_000 });
  }
});
