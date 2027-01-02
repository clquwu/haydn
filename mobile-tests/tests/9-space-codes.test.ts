import { execFileSync } from 'node:child_process';
import { join } from 'node:path';
import { expect, test, type Phone } from './support/phones';
import { closeSpaceSheet, fill, fillInSheet, joinSpace, openTab, tapAdd, tapInSheet, text } from './support/haydn';

// Needs Alice and Bob from 1-chat.test.ts, and hub 1 started with HAYDN_SPACES_CREATED_BY=invited.
const HUB = process.env.HAYDN_HUB_URL ?? 'http://10.0.2.2:8788';
const HUB_DATA = join(__dirname, '../.run/space-data');
const SPACE_NODE = join(process.env.HAYDN_BIN ?? join(__dirname, '../../../haydn-nodes/target/release'), 'haydn-space-node');

const INVITED_HINT = 'To create a Space on this server, you need a code from whoever runs it. Ask them for one, or use the address of another server.';
const CODE_FIELD_LABEL = 'Code for this server';
const CODE_HELPER = 'You can join Spaces there without one.';
const CODE_NEEDED = 'This server needs a code to create a Space.';
const CODE_USED = 'This code was used already. Each one is for one Space. Ask whoever runs the server for a new one.';

const tag = Date.now().toString(36).slice(-4);
const firstSpace = `Coded ${tag}`;
const secondSpace = `Again ${tag}`;
let inviteCode = '';
let spaceLink = '';

test.describe.configure({ mode: 'serial' });

function makeInviteCode(): string {
  // Output from haydn-space-node: "Code {number}, for one Space within {days} days:\n{code}"
  const out = execFileSync(SPACE_NODE, ['code', 'invite', '--data-dir', HUB_DATA], { encoding: 'utf8' });
  const lines = out.trim().split('\n').map((line) => line.trim()).filter(Boolean);
  const code = lines.at(-1) ?? '';
  expect(code, `unexpected output from code invite: ${out}`).toMatch(/^[A-Za-z0-9_-]{8,}$/);
  return code;
}

async function openCreateSpace(phone: Phone) {
  await openTab(phone, 'Spaces');
  await tapAdd(phone);
  await text(phone, 'Create Space').first().tap();
  await expect(phone.screen.getByLabel('Space name')).toBeVisible({ timeout: 30_000 });
}

test('creating a Space without a code shows the invited hint and is refused', async ({ phones: { alice } }) => {
  test.setTimeout(180_000);
  await openCreateSpace(alice);
  // Fill hub before name so the hub field loses focus and triggers the invited-code check.
  await fillInSheet(alice, alice.screen.getByLabel('Space hub address'), HUB);
  await fill(alice.screen.getByRole('textfield').first(), firstSpace);
  await alice.screen.keyboard.hide();
  await expect(text(alice, INVITED_HINT)).toBeVisible({ timeout: 45_000 });
  await expect(alice.screen.getByLabel(CODE_FIELD_LABEL)).toBeVisible();
  await expect(text(alice, CODE_HELPER)).toBeVisible();
  await tapInSheet(alice, text(alice, 'Create Space').last());
  await expect(text(alice, CODE_NEEDED)).toBeVisible({ timeout: 60_000 });
});

test('a generated code creates one Space and is refused for a second one', async ({ phones: { alice } }) => {
  test.setTimeout(240_000);
  inviteCode = makeInviteCode();
  await fillInSheet(alice, alice.screen.getByLabel(CODE_FIELD_LABEL), inviteCode);
  await alice.screen.keyboard.hide();
  await tapInSheet(alice, text(alice, 'Create Space').last());
  await text(alice, 'Invite').first().tap({ timeout: 60_000 });
  const [id, code] = [await text(alice, /^sp-[0-9a-f]{32}$/).getText(), await text(alice, /^[0-9a-f]{24}$/).getText()];
  await alice.screen.getByLabel('Close Invite people').tap();
  spaceLink = `haydn://space/${id}?code=${code}&hub=${encodeURIComponent(HUB)}`;

  // Reuse the same one-use code for a second Space.
  await openCreateSpace(alice);
  await fillInSheet(alice, alice.screen.getByLabel('Space hub address'), HUB);
  await fill(alice.screen.getByRole('textfield').first(), secondSpace);
  await alice.screen.keyboard.hide();
  await expect(text(alice, INVITED_HINT)).toBeVisible({ timeout: 45_000 });
  await fillInSheet(alice, alice.screen.getByLabel(CODE_FIELD_LABEL), inviteCode);
  await alice.screen.keyboard.hide();
  await tapInSheet(alice, text(alice, 'Create Space').last());
  await expect(text(alice, CODE_USED)).toBeVisible({ timeout: 60_000 });
  await closeSpaceSheet(alice);
});

test('Bob can join the Space without a creation code', async ({ phones: { bob } }) => {
  test.setTimeout(180_000);
  await joinSpace(bob, firstSpace, spaceLink);
});
