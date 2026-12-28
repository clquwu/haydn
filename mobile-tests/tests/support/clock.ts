import { adb } from './haydn';
import type { Phone } from './phones';

/** Whether the phone set its clock itself. Kept on the phone, so an interrupted run doesn't lose it. */
const BEFORE = 'haydn_test_auto_time';
const setting = (phone: Phone, name: string) => adb(phone, 'shell', `settings get global ${name}`).trim();
const setClock = (phone: Phone, minutes: number) => adb(phone, 'shell', `cmd alarm set-time ${Date.now() + minutes * 60_000}`);

/** Moves the phones' clocks. 0 returns them to this computer's time. */
export function moveClocks(phones: Phone[], minutes: number) {
  for (const phone of phones) {
    if (setting(phone, BEFORE) === 'null') adb(phone, 'shell', `settings put global ${BEFORE} ${setting(phone, 'auto_time')}`);
    adb(phone, 'shell', 'settings put global auto_time 0');
    setClock(phone, minutes);
  }
}

export function restoreClocks(phones: Phone[]) {
  for (const phone of phones) {
    const before = setting(phone, BEFORE);
    if (before === 'null') continue;
    setClock(phone, 0);
    adb(phone, 'shell', `settings put global auto_time ${before}`);
    adb(phone, 'shell', `settings delete global ${BEFORE}`);
  }
}
