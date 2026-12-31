import { execFileSync } from 'node:child_process';
import { talks } from './support/calls';
import { expect, serial, test, type Phone } from './support/phones';
import { openTab, text } from './support/haydn';

// Needs the group from 4-groups-spaces.test.ts, and `turnserver`.

/** How many different colors the phone shows where [label] is. A video that never came is one flat area. */
async function colors(phone: Phone, label: string) {
  const box = (await phone.screen.getByLabel(label).boundingBox())!;
  const raw = execFileSync('adb', ['-s', serial(phone), 'exec-out', 'screencap'], { maxBuffer: 64 * 1024 * 1024, timeout: 20_000 });
  const width = raw.readUInt32LE(0);
  const seen = new Set<number>();
  for (let y = Math.round(box.y + 8); y < box.y + box.height * 0.7; y += 17) {
    for (let x = Math.round(box.x + 8); x < box.x + box.width - 8; x += 17) {
      const at = 16 + (y * width + x) * 4;
      seen.add(((raw[at] >> 4) << 8) | ((raw[at + 1] >> 4) << 4) | (raw[at + 2] >> 4));
    }
  }
  return seen.size;
}

const expectPicture = (phone: Phone, label: string) => expect.poll(() => colors(phone, label), { timeout: 30_000 }).toBeGreaterThan(12);

test('cameras can be turned on and off in a group call', async ({ phones: { alice, bob } }) => {
  await openTab(alice, 'Chats');
  await openTab(bob, 'Chats');
  await text(alice, /^Trip /).first().tap();
  await text(bob, /^Trip /).first().tap();
  await alice.screen.getByLabel('Audio call').tap();
  await bob.screen.getByLabel('Answer with audio').tap();
  await talks(alice);
  await talks(bob);

  await alice.screen.getByLabel('Turn video on').tap();
  await expect(alice.screen.getByLabel('Your camera')).toBeVisible();
  await expect(bob.screen.getByLabel('Video of Alice')).toBeVisible();
  await expectPicture(bob, 'Video of Alice');

  // Bob's camera goes the other way over the connection that Alice's phone asked for.
  await bob.screen.getByLabel('Turn video on').tap();
  await expect(alice.screen.getByLabel('Video of Bob')).toBeVisible();
  await expectPicture(alice, 'Video of Bob');

  await alice.screen.getByLabel('Turn video off').tap();
  await expect(bob.screen.getByLabel('Video of Alice')).not.toBeVisible();
  await expect(alice.screen.getByLabel('Your camera')).not.toBeVisible();
  await alice.screen.getByLabel('Turn video on').tap();
  await expect(bob.screen.getByLabel('Video of Alice')).toBeVisible();
  await expectPicture(bob, 'Video of Alice');

  await alice.screen.getByLabel('End call').tap();
  // It can end by itself in between.
  if (await bob.screen.getByLabel('End call').isVisible()) await bob.screen.getByLabel('End call').tap({ timeout: 2_000 }).catch(() => {});
  await expect(bob.screen.getByLabel('Attach photo or file')).toBeVisible();
});
