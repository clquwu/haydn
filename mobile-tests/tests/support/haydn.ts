import { expect } from '@mobilewright/test';
import { execFileSync } from 'node:child_process';
import { join } from 'node:path';
import { APP, serial, textsOn, type Phone } from './phones';

export const RELAY = process.env.HAYDN_RELAY_URL ?? 'http://10.0.2.2:8787';

export const field = (phone: Phone, index = 0) => phone.screen.getByRole('textfield').nth(index);
export const text = (phone: Phone, value: string | RegExp) => phone.screen.getByText(value);

type Locator = ReturnType<typeof field>;

/** Types into a field, but only once it has focus. Typing straight after a tap can land in the previous field. */
export async function fill(target: Locator, value: string) {
  await expect.poll(async () => {
    if (!(await target.isFocused())) await target.tap();
    return target.isFocused();
  }, { timeout: process.env.HAYDN_PHONE_A ? 60_000 : 20_000 }).toBe(true);
  await target.fill(value);
}

/** On the first setup screen: another server than the usual one. */
export async function useServers(phone: Phone, relays: string) {
  const open = text(phone, 'Server addresses (comma-separated)');
  // A tap while the screen still moves can get lost.
  await expect.poll(async () => {
    if (!(await open.isVisible())) await phone.screen.getByLabel('Network settings').tap({ timeout: 2_000 }).catch(() => {});
    await new Promise((next) => setTimeout(next, 700));
    return open.isVisible();
  }, { timeout: 30_000 }).toBe(true);
  await fill(phone.screen.getByRole('textfield').first(), relays);
  await phone.screen.keyboard.hide();
  await expect.poll(async () => {
    await text(phone, 'Done').tap({ timeout: 2_000 }).catch(() => {});
    await new Promise((next) => setTimeout(next, 700));
    return open.isVisible();
  }, { timeout: 30_000 }).toBe(false);
}

/** Goes from one setup screen to the next one, which has [title]. */
export async function setupStep(phone: Phone, button: string, title: string | RegExp) {
  await expect.poll(async () => {
    if (await text(phone, title).isVisible()) return true;
    await phone.screen.keyboard.hide();
    await text(phone, button).tap({ timeout: 2_000 }).catch(() => {});
    await new Promise((next) => setTimeout(next, 700));
    return text(phone, title).isVisible();
  }, { timeout: 45_000 }).toBe(true);
}

/** Goes through the setup from its first screen. Pass `invite` when the phone already opened an invite link. */
export async function createAccount(phone: Phone, name: string, invite?: { hello: string }, relays = RELAY) {
  await useServers(phone, relays);
  await setupStep(phone, 'Create account', 'What’s your name?');
  await fill(field(phone, 0), name);
  await setupStep(phone, 'Continue', 'Choose a username');
  await setupStep(phone, 'Skip', invite ? /^(Say hello to|Got an invite)/ : 'Got an invite?');
  if (invite) {
    await fill(phone.screen.getByRole('textfield').last(), invite.hello);
    await phone.screen.keyboard.hide();
  }
  await text(phone, invite ? 'Finish & send hello' : 'Finish').tap();
  await skipLockStep(phone);
}

/** The last step of the setup and of a restore, on a phone with a screen lock. */
export async function skipLockStep(phone: Phone, done = phone.screen.getByLabel('New chat'), timeout = 40_000) {
  await expect.poll(async () => {
    if (await done.isVisible()) return true;
    if (await text(phone, 'Lock Haydn too?').isVisible()) await text(phone, 'Not now').tap({ timeout: 2_000 }).catch(() => {});
    return done.isVisible();
  }, { timeout }).toBe(true);
}

/** Reads the invite that a phone shows. Haydn blocks screenshots there, so copy the link and paste it in the next tab. */
export async function inviteLink(phone: Phone) {
  await expect(text(phone, 'Copy link')).toBeVisible();
  await text(phone, 'Copy link').tap();
  await text(phone, 'Join').first().tap();
  await phone.screen.getByLabel('Paste').tap();
  const link = (await text(phone, /^haydn:\/\//).first().getText()).trim();
  await text(phone, 'Invite').first().tap();
  return link;
}

export async function send(phone: Phone, message: string) {
  const field = phone.screen.getByRole('textfield').last();
  await fill(field, message);
  // A keyboard that is still sliding up moves the button away from the tap.
  await expect.poll(async () => {
    const button = phone.screen.getByLabel('Send message');
    // It is gone as soon as the message is sent, which can take longer than the wait below.
    if (await button.isVisible()) await button.tap({ timeout: 2_000 }).catch(() => {});
    await new Promise((done) => setTimeout(done, 300));
    return (await field.getText()).includes(message);
  }, { timeout: 15_000 }).toBe(false);
}

/** Empties the app on both phones and opens it. The tests before may have used the same phones. */
export async function startOver(...phones: Phone[]) {
  servers('apps');
  for (const phone of phones) {
    // A test that failed can have left it without a network.
    setOffline(phone, false);
    await phone.launchApp(APP);
  }
}

/** Opens the chat with `name`, from the chat list or if it is already open. */
export async function openChat(phone: Phone, name: string) {
  const composer = phone.screen.getByLabel('Attach photo or file');
  // The name at the top. A message in another chat can have it too.
  // A channel looks the same, and there it can be the author of a message.
  const inChannel = await phone.screen.getByLabel('Show channels or swipe right').isVisible();
  if (!inChannel && await composer.isVisible() && ((await text(phone, name).first().boundingBox().catch(() => null))?.y ?? 9_999) < 300) return;
  // From another chat, and from the settings where the test before may have ended.
  await openTab(phone, 'Chats');
  await text(phone, name).first().tap();
  await expect(composer).toBeVisible();
}

/** Leaves any open chat, sheet or keyboard and opens a bottom tab. */
export async function openTab(phone: Phone, tab: 'Chats' | 'Spaces' | 'You') {
  // A test that failed can have left the app lock on.
  if (lockAsks(phone)) await enterPin(phone, async () => !lockAsks(phone));
  await phone.screen.keyboard.hide();
  for (const label of ['Close sheet', 'Close settings', 'Back to chats', 'Show channels or swipe right']) {
    const button = phone.screen.getByLabel(label).first();
    if (await button.isVisible()) await button.tap();
  }
  // A page that is scrolled down has no close button in sight. After a start it only takes a moment, and going back would close the app.
  const tabs = phone.screen.getByLabel('New chat').or(text(phone, 'Spaces')).first();
  await expect.poll(() => tabs.isVisible(), { timeout: 4_000 }).toBe(true).catch(() => {});
  for (let i = 0; i < 3 && !(await tabs.isVisible()); i++) {
    if (/mCurrentFocus=.*launcher/i.test(adb(phone, 'shell', 'dumpsys window'))) {
      adb(phone, 'shell', `am start -n ${APP}/.MainActivity`);
      await expect.poll(() => tabs.isVisible(), { timeout: 15_000 }).toBe(true).catch(() => {});
      continue;
    }
    // While the app starts there is only what Android shows itself.
    const isStarting = () => textsOn(phone).split('\n').every((line) =>
      /^$|^(Back|Home|Recents)$|^\d\d?:\d\d|signal|^Battery|notification: |^Error/.test(line));
    if (isStarting()) await expect.poll(isStarting, { timeout: 30_000 }).toBe(false);
    else {
      adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
      await new Promise((done) => setTimeout(done, 700));
    }
  }
  await text(phone, tab).last().tap();
}

/** Below this, a tap presses the buttons of Android instead, for example Back. The list goes on underneath. */
const SCREEN_BOTTOM = 2_150;

/** A row of the settings, once the list has stopped moving. */
export async function settingsRow(phone: Phone, title: string | RegExp): Promise<Locator> {
  await openTab(phone, 'You');
  return rowInSheet(phone, title);
}

/** The same in a sheet that is open. */
export async function rowInSheet(phone: Phone, title: string | RegExp): Promise<Locator> {
  const row = text(phone, title).first();
  const place = async () => await row.isVisible() ? (await row.boundingBox().catch(() => null))?.y : undefined;
  let before: number | undefined;
  for (let swipes = 0; swipes < 10;) {
    await new Promise((done) => setTimeout(done, 500));
    const now = await place();
    if (process.env.HAYDN_SAY) console.log(`${title} at ${now}`);
    if (now !== undefined && now <= SCREEN_BOTTOM && now === before) break;
    before = now;
    if (now === undefined || now > SCREEN_BOTTOM) { await phone.screen.swipe('up'); swipes++; }
  }
  return row;
}

/** Taps something in a sheet. It can be below the visible part, half behind its edge, or still moving. */
export async function tapInSheet(phone: Phone, what: Locator) {
  await liftInSheet(phone, what);
  await what.tap();
}

/** The same for a field. At the lower edge it counts as visible, but a tap there ends up on the bar of the phone. */
export async function fillInSheet(phone: Phone, field: Locator, value: string) {
  await liftInSheet(phone, field);
  await fill(field, value);
}

/** For the owner of a Space, with its hub settings open. The field for it is the last one there. */
export async function addBackupHub(phone: Phone, hub: string) {
  const add = text(phone, 'Add backup hub');
  for (let i = 0; i < 8 && !(await add.isVisible()); i++) await phone.screen.swipe('up');
  // One from the signed list of servers can be there from the start.
  if (await text(phone, `Backup · ${hub}`).isVisible()) return;
  await fill(phone.screen.getByRole('textfield').last(), hub);
  await phone.screen.keyboard.hide();
  await tapInSheet(phone, add);
  await expect(text(phone, 'Hub added.')).toBeVisible({ timeout: 30_000 });
  // It is empty again, or gone with the third hub.
  await expect.poll(async () => (await phone.screen.getByRole('textfield').last().getText().catch(() => '')).includes(hub), { timeout: 30_000 }).toBe(false);
}

async function liftInSheet(phone: Phone, what: Locator) {
  if (!(await what.isVisible())) await what.scrollIntoViewIfNeeded({ maxSwipes: 12 }).catch(() => what.scrollIntoViewIfNeeded({ direction: 'down' }));
  let before: number | undefined;
  for (let swipes = 0; swipes < 4;) {
    const box = await what.boundingBox().catch(() => null);
    if (!box) { await what.scrollIntoViewIfNeeded({ direction: 'down' }); before = undefined; swipes++; continue; }
    if (box.y === before) {
      if (box.y + box.height <= SCREEN_BOTTOM) break;
      await phone.screen.swipe('up');
      swipes++;
    }
    before = box.y;
    await new Promise((done) => setTimeout(done, 300));
  }
}

/** Closes the sheet of a Space. One that is still saving ignores the back button, and its own button can be scrolled out of sight. */
export async function closeSpaceSheet(phone: Phone) {
  await phone.screen.keyboard.hide();
  const sheet = phone.screen.getByLabel('Drag handle');
  await expect.poll(async () => {
    if (await sheet.isVisible()) adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
    await new Promise((done) => setTimeout(done, 700));
    return sheet.isVisible();
  }, { timeout: 30_000 }).toBe(false);
}

/** Waits for one of `what` below the message `before`. Counting doesn't work: a long chat only has what is on the screen. */
export async function arrivesBelow(phone: Phone, what: Locator, before: string, timeout = 30_000) {
  await expect.poll(async () => {
    const line = await text(phone, before).last().boundingBox().catch(() => null);
    for (let i = await what.count() - 1; i >= 0; i--) {
      const box = await what.nth(i).boundingBox().catch(() => null);
      if (box && (!line || box.y > line.y)) return true;
    }
    return false;
  }, { timeout }).toBe(true);
}

/** Long-presses a message until its bar opens. A press misses while a new message is still sliding in. */
export async function openActions(phone: Phone, message: string) {
  await expect.poll(async () => {
    // Where somebody can only react there is no button to reply, and a bar with many buttons has fewer emoji.
    const open = async () => (await phone.screen.getByLabel('Reply to message').isVisible()) || text(phone, '🙏').isVisible();
    if (!(await open())) await text(phone, message).last().longPress();
    return open();
  }, { timeout: 15_000 }).toBe(true);
}

/** The buttons that don't fit into the bar of a held message are behind the last one. */
export async function moreActions(phone: Phone) {
  const more = phone.screen.getByLabel('More actions');
  if (await more.isVisible()) await more.tap();
}

/** Taps a button in the bar that `openActions` opened. */
export async function tapAction(phone: Phone, label: string) {
  const button = phone.screen.getByLabel(label);
  if (!(await button.isVisible())) await moreActions(phone);
  await button.tap();
}

/** Whether the bar of a message has a button, also behind "More actions". Closes the bar again. */
export async function offers(phone: Phone, message: string, label: string) {
  await openActions(phone, message);
  const button = phone.screen.getByLabel(label);
  if (!(await button.isVisible())) await moreActions(phone);
  const found = await button.isVisible();
  adb(phone, 'shell', 'input keyevent KEYCODE_BACK');
  await expect(phone.screen.getByLabel('Reply to message')).not.toBeVisible();
  return found;
}

/** Opens an invite to the Space `name`, joins it, and shows its channels. The owner is the only other member. */
export async function joinSpace(phone: Phone, name: string, link: string) {
  await phone.openUrl(link);
  await text(phone, 'Join Space').last().tap();
  await expect(text(phone, 'Join Space')).not.toBeVisible();
  // A phone that was in a channel shows one of the new Space.
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await expect(text(phone, name).first()).toBeVisible();
  await expect(text(phone, '2 members')).toBeVisible();
}

/** Opens the sheet for a new Space. Without any Space its buttons are on the screen already. */
export async function tapAdd(phone: Phone) {
  const add = text(phone, 'Add').first();
  await expect(add.or(text(phone, 'Create Space')).first()).toBeVisible({ timeout: 5_000 }).catch(() => {});
  if (await text(phone, 'Create Space').first().isVisible()) return;
  // Past the edge once there are more than four Spaces.
  const [width, height] = /(\d+)x(\d+)\s*$/.exec(adb(phone, 'shell', 'wm size').trim())!.slice(1).map(Number);
  const y = Math.round(height * 0.063);
  for (let i = 0; i < 10; i++) {
    // Half of it can be on the screen, where a tap in its middle goes beside it and Android refuses one past the edge.
    const box = await add.boundingBox().catch(() => null);
    if (box && box.x + box.width / 2 < width - 20) {
      await add.tap();
      await new Promise((done) => setTimeout(done, 1_000));
      if (await text(phone, 'Create Space').first().isVisible()) return;
    }
    // A long swipe over the end of the strip goes on to the channel.
    adb(phone, 'shell', `input swipe ${Math.round(width * 0.85)} ${y} ${Math.round(width * 0.55)} ${y} 700`);
    await new Promise((done) => setTimeout(done, 700));
  }
  throw new Error('The button that adds a Space was not found');
}

/** Opens a channel of the open Space, once its channel list has finished sliding away. */
export async function openChannel(phone: Phone, name: string) {
  await phone.screen.keyboard.hide();
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await text(phone, name).first().tap();
  // Android can't read a screen that is losing parts of itself, and the test tool then gives up instead of looking again.
  await new Promise((done) => setTimeout(done, 700));
  await expect.poll(() => channels.isVisible().catch(() => false), { timeout: 20_000 }).toBe(true);
}

/**
 * Opens a channel of the Space from 4-groups-spaces.test.ts. Other tests leave Spaces of their own, which have a "general" too, and
 * then two phones can look at different ones.
 */
export async function openClub(phone: Phone, channel = 'general') {
  await openTab(phone, 'Spaces');
  await phone.screen.keyboard.hide();
  const channels = phone.screen.getByLabel('Show channels or swipe right');
  if (await channels.isVisible()) await channels.tap();
  await text(phone, /^Club /).first().tap();
  await openChannel(phone, channel);
}

/** The titles and texts of the notifications Haydn is showing. The test tool can't see the banner itself. */
export const notifications = (phone: Phone) =>
  adb(phone, 'shell', "dumpsys notification --noredact | grep -E 'NotificationRecord|android.title=|android.text=' || true")
    .split('NotificationRecord').filter((n) => n.includes(`pkg=${'chat.haydn.app'}`)).join('\n');

/** Turns all of a phone's networking off or on. */
export function setOffline(phone: Phone, offline: boolean) {
  // Changing the network can drop the emulator's own connection for a moment.
  adb(phone, 'wait-for-device');
  adb(phone, 'shell', 'cmd', 'connectivity', 'airplane-mode', offline ? 'enable' : 'disable');
  adb(phone, 'wait-for-device');
}

/** Runs scripts/two-phones.sh, for example `servers('stop', 'relay')`. */
export const servers = (...command: string[]) =>
  // HAYDN_SERVERS is a program that does the same with servers elsewhere, for tests against real ones.
  execFileSync(process.env.HAYDN_SERVERS ?? join(__dirname, '../../scripts/two-phones.sh'), command, { stdio: ['ignore', 'ignore', 'inherit'] });

/** Gives up after a minute: while it waits for an emulator that is gone, not even the time limit of the test counts. */
export const adb = (phone: Phone, ...args: string[]) =>
  execFileSync('adb', ['-s', serial(phone), ...args], { encoding: 'utf8', timeout: 60_000, maxBuffer: 64 * 1024 * 1024 });

/** Puts a file from tests/fixtures on a phone, where the photo and file pickers can find it. */
export const pushFixture = (phone: Phone, name: string, target: string) => pushFile(phone, join(__dirname, '../fixtures', name), target);

export function pushFile(phone: Phone, path: string, target: string) {
  adb(phone, 'push', path, target);
  // It keeps the date it has here, and the pickers show the newest first.
  adb(phone, 'shell', 'touch', target);
  // Before Android 11, one file at a time.
  if (Number(adb(phone, 'shell', 'getprop ro.build.version.sdk')) < 30) {
    adb(phone, 'shell', `am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d 'file://${target}'`);
  } else {
    adb(phone, 'shell', 'content call --uri content://media --method scan_volume --arg external_primary');
  }
}

/** From the sheet for attachments to the files in Downloads. An older Android starts with a list that leaves most of them out. */
export async function openFiles(phone: Phone) {
  await text(phone, 'File').tap();
  if (Number(adb(phone, 'shell', 'getprop ro.build.version.sdk')) >= 30) return;
  await phone.screen.getByLabel('Show roots').tap();
  await text(phone, 'Downloads').last().tap();
}

/** Taps the newest photo in the picker. Without a photo picker, Android shows its files, with their names. */
export async function tapNewestPhoto(phone: Phone, name?: string) {
  await showRecent(phone);
  const byName = name && Number(adb(phone, 'shell', 'getprop ro.build.version.sdk')) < 33;
  const photo = byName ? new RegExp(`^${name.replace('.', '\\.')}($|,)`) : /^((Photo|GIF|Animated).* taken on|[\w-]+\.(png|jpg|heic|gif)($|,))/i;
  await text(phone, photo).first().tap();
}

/** Chooses the newest photo for a chat or channel, which can take several, and sends it. */
export async function sendNewestPhoto(phone: Phone, name?: string) {
  await tapNewestPhoto(phone, name);
  await sendChosen(phone);
}

/** Closes the picker, if it still waits for more photos, and sends what is above the text field. */
export async function sendChosen(phone: Phone) {
  const add = text(phone, /^(Add|Done)( \(\d+\))?$/);
  await expect(phone.screen.getByLabel('Send message').or(add).first()).toBeVisible();
  if (await add.isVisible()) await add.tap();
  await phone.screen.getByLabel('Send message').tap();
}

/** The files of an older Android open where they were left. */
async function showRecent(phone: Phone) {
  if (Number(adb(phone, 'shell', 'getprop ro.build.version.sdk')) >= 33) return;
  await phone.screen.getByLabel('Show roots').tap();
  await text(phone, 'Recent').last().tap();
}

/** Everything Haydn asks for. Before Android 13 nobody has to allow notifications. */
export function allow(phone: Phone) {
  const permissions = ['RECORD_AUDIO', 'CAMERA'];
  if (Number(adb(phone, 'shell', 'getprop ro.build.version.sdk')) >= 33) permissions.push('POST_NOTIFICATIONS');
  for (const p of permissions) adb(phone, 'shell', 'pm', 'grant', APP, `android.permission.${p}`);
}

const lockAsks = (phone: Phone) =>
  /ConfirmLock|ConfirmDeviceCredential|BiometricPrompt|Credential/.test(adb(phone, 'shell', 'dumpsys window | grep mCurrentFocus'));

/** Unlocks with the PIN set by scripts/two-phones.sh, once the system's lock screen is in front. */
export async function enterPin(phone: Phone, done: () => Promise<boolean>) {
  await expect.poll(async () => {
    if (await done()) return true;
    if (lockAsks(phone)) {
      adb(phone, 'shell', 'input text 1234; input keyevent KEYCODE_ENTER');
      await new Promise((r) => setTimeout(r, 2_000));
    }
    return done();
  }, { timeout: 40_000 }).toBe(true);
}

/** A button of a call on the lock screen, which folds them away when there are other notifications. */
export async function lockedCallButton(phone: Phone, name: RegExp) {
  const button = text(phone, name).first();
  if (!(await button.isVisible())) {
    const arrow = phone.screen.getByLabel('Expand').first();
    await expect(arrow).toBeVisible();
    // Android 9 to 11 always fold them, and there the lock screen wants two quick taps.
    if (Number(adb(phone, 'shell', 'getprop ro.build.version.sdk')) < 31) await arrow.doubleTap();
    else await arrow.tap();
  }
  await button.tap();
}

export function lock(phone: Phone) {
  adb(phone, 'shell', 'svc power stayon false; input keyevent KEYCODE_SLEEP');
}

export async function unlock(phone: Phone) {
  adb(phone, 'shell', 'svc power stayon true; input keyevent KEYCODE_WAKEUP');
  await expect.poll(() => {
    // Android 9 only has the second one. Android 11 says other things on the same line.
    const windows = adb(phone, 'shell', 'dumpsys window | grep -E "isKeyguardShowing=|mIsShowing="');
    if ((/isKeyguardShowing=(\w+)/.exec(windows) ?? /mIsShowing=(\w+)/.exec(windows))?.[1] === 'false') return true;
    adb(phone, 'shell', 'wm dismiss-keyguard; sleep 2; input text 1234; sleep 1; input keyevent KEYCODE_ENTER; sleep 1');
    return false;
  }, { timeout: 30_000 }).toBe(true);
}

type SeenNode = { text?: string; checked?: boolean; children?: SeenNode[] };

/**
 * Whether the switch in the settings is on. The row has to be on the screen. This reads with Mobilewright's own program: Android
 * ends every other one while that is connected. It only names switches that are on, so callers wait after tapping.
 */
export function isOn(phone: Phone, title: string) {
  const program = `mobilecli-${process.platform}-${process.arch === 'x64' ? 'amd64' : process.arch}`;
  const cli = join(__dirname, '../../node_modules/@mobilenext', program, program);
  const screen = JSON.parse(execFileSync(cli, ['dump', 'ui', '--device', phone.id], { encoding: 'utf8', timeout: 30_000, stdio: 'pipe' }));
  let found: boolean | undefined;
  const look = (one: SeenNode, on: boolean) => {
    if (one.text === title) found = on || one.checked === true;
    one.children?.forEach((child) => look(child, on || one.checked === true));
  };
  screen.data.elements.forEach((one: SeenNode) => look(one, false));
  if (found === undefined) throw new Error(`"${title}" is not on the screen`);
  return found;
}
