import { APP, expect, type Phone } from './phones';
import { adb, openTab, send, settingsRow, text } from './haydn';
import { keepIfSlow } from './slow';

export const TITLE = 'Send messages over Quilibrium';
export const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
export const open = (phone: Phone) => adb(phone, 'shell', `am start -n ${APP}/.MainActivity`);
/** What the app's test build says about it. */
export const log = (phone: Phone) => adb(phone, 'logcat', '-d', '-s', 'HaydnQuilibrium:*').toString();
/** Android 10 sometimes says "failed to clear the 'main' log", and does it the next time. */
export const forgetLog = (phone: Phone) => {
  for (let i = 0; i < 4; i++) try { return adb(phone, 'logcat', '-c'); } catch { /* Again. */ }
  return adb(phone, 'logcat', '-c');
};

/** `address id operator` in each line. */
export function writeNodes(phone: Phone, known: string[]) {
  adb(phone, 'shell', `run-as ${APP} sh -c 'mkdir -p files; echo "${known.join('\\n')}" > files/quilibrium-nodes'`);
}

export async function turn(phone: Phone, on: boolean) {
  await phone.screen.keyboard.hide();
  const row = await settingsRow(phone, TITLE);
  // It may have been the other way already.
  for (let i = 0; i < 2; i++) {
    forgetLog(phone);
    await row.tap();
    await expect.poll(() => log(phone)).toMatch(/turned (on|off)/);
    if (log(phone).includes(on ? 'turned on' : 'turned off')) break;
  }
  await openTab(phone, 'Chats');
}

export async function talk(from: Phone, to: Phone, message: string, timeout = 30_000) {
  await send(from, message);
  const sent = Date.now();
  await expect(text(to, message).last()).toBeVisible({ timeout });
  keepIfSlow(message, Date.now() - sent, { from, to });
}

/** Sends until it goes over the nodes, which both phones first have to agree on. */
export async function goesOverNodes(alice: Phone, bob: Phone, tag: string, timeout = 60_000) {
  const until = Date.now() + timeout;
  for (let i = 0; ; i++) {
    [alice, bob].forEach(forgetLog);
    await talk(alice, bob, `Agreed ${tag} ${i}`);
    await talk(bob, alice, `Yes ${tag} ${i}`);
    if ([alice, bob].every((phone) => log(phone).includes('sent to nodes'))) return;
    if (Date.now() > until) throw new Error(`still over the servers\n${log(alice)}\n${log(bob)}`);
    await wait(3);
  }
}
