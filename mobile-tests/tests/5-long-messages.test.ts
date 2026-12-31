import { APP, expect, test, type Phone } from './support/phones';
import { adb, openTab, text } from './support/haydn';

// Needs the chat between Alice and Bob from 1-chat.test.ts and the group from 4-groups-spaces.test.ts.
// A message may have 28 KB. Typing that takes too long, so it comes from "another app", which gives up to 7168 letters at once.
const tag = Date.now().toString(36).slice(-4);
const piece = (from: number) => Array.from({ length: 1_000 }, (_, i) => `w${String(from + i).padStart(5, '0')}`).join(' ');

async function share(phone: Phone, chat: string | RegExp, words: string) {
  adb(phone, 'shell', `am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT '${words}' ${APP}/.MainActivity`);
  await expect(text(phone, 'Send to')).toBeVisible();
  await text(phone, chat).last().tap();
  await text(phone, 'Continue').tap();
  await expect(text(phone, 'Send to')).not.toBeVisible();
}

for (const [where, chat, hers] of [['a chat', 'Bob', 'Alice'], ['a group', /^Trip /, /^Trip /]] as const) {
  test(`${where} takes a message of 28 KB, and says so when one is longer`, async ({ phones: { alice, bob } }) => {
    test.setTimeout(300_000);
    const mark = `${where.slice(2)}${tag}`;
    const pieces = [`Begin${mark} ${piece(0)}`, piece(1_000), piece(2_000), `${piece(3_000).slice(0, 6_900)} End${mark}`];
    await openTab(bob, 'Chats');
    await text(bob, hers).first().tap();
    await openTab(alice, 'Chats');
    for (const words of pieces) await share(alice, chat, words);
    await alice.screen.getByLabel('Send message').tap();

    const whole = text(bob, new RegExp(`Begin${mark}`));
    await expect(whole).toBeVisible({ timeout: 60_000 });
    expect(await whole.getText()).toBe(pieces.join('\n'));

    for (const words of [...pieces, piece(4_000)]) await share(alice, chat, words.replace(mark, `${mark}more`));
    await alice.screen.getByLabel('Send message').tap();
    await expect(text(alice, /^This message is too long/)).toBeVisible();
    await expect(text(bob, new RegExp(`Begin${mark}more`))).not.toBeVisible();
  });
}
