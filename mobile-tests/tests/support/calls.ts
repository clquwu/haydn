import { expect, textsOn, type Phone } from './phones';

const seconds = (phone: Phone) => (textsOn(phone).match(/^\d\d:\d\d$/gm) ?? []).map((time) => Number(time.slice(0, 2)) * 60 + Number(time.slice(3)));

/** Whether the time of a call goes on. The times of the messages in the chat behind it look the same, but stand still. */
export async function isTalking(phone: Phone) {
  const before = seconds(phone);
  await new Promise((done) => setTimeout(done, 1_200));
  return seconds(phone).some((now) => !before.includes(now) && before.some((then) => now > then && now - then < 45));
}

/** Waits until the phone is in a call that is connected. */
export async function talks(phone: Phone, timeout = 30_000) {
  await expect.poll(() => isTalking(phone), { timeout }).toBe(true);
}
