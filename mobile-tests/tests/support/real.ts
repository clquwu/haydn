import { execFileSync } from 'node:child_process';
import { writeFileSync } from 'node:fs';
import { expect } from '@mobilewright/test';

/**
 * A real phone that belongs to somebody. Only through adb, so nothing is installed on it except the test copy of Haydn
 * (-Phaydn.testCopy=true). It touches no setting, no lock and no other app, and stops when another app is in front.
 */
export const REAL_APP = 'chat.haydn.app.test';
type Node = { text: string; label: string; field: boolean; focused: boolean; clickable: boolean; x: number; y: number; top: number; bottom: number };
const wait = (seconds: number) => new Promise((done) => setTimeout(done, seconds * 1_000));
const plain = (value: string) => value.replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(Number(n)))
  .replace(/&quot;/g, '"').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&apos;/g, "'").replace(/&amp;/g, '&');

export class RealPhone {
  constructor(readonly serial: string) {}

  adb(...args: string[]) {
    // Mobilewright must not see this phone, because it starts a helper on it. So the emulators have an adb server of their own.
    return execFileSync('adb', ['-s', this.serial, ...args], { encoding: 'utf8', timeout: 60_000, stdio: 'pipe', maxBuffer: 64 << 20,
      env: { ...process.env, ANDROID_ADB_SERVER_PORT: '5037' } });
  }
  shell(command: string) { return this.adb('shell', command); }

  /** What is on the screen, or nothing while it moves too much. Texts of other apps are never read. */
  nodes(): Node[] {
    let xml = '';
    const file = '/data/local/tmp/haydn-test.xml';
    try { xml = this.shell(`uiautomator dump --compressed ${file} >/dev/null 2>&1; cat ${file}; rm -f ${file}`); } catch { return []; }
    const found: Node[] = [];
    for (const [, tag] of xml.matchAll(/<node ([^>]*)>/g)) {
      const at = (name: string) => plain(new RegExp(` ?${name}="([^"]*)"`).exec(tag)?.[1] ?? '');
      if (at('package') !== REAL_APP) continue;
      const [left, top, right, bottom] = [...at('bounds').matchAll(/\d+/g)].map(Number);
      found.push({ text: at('text'), label: at('content-desc'), field: at('class') === 'android.widget.EditText',
        focused: at('focused') === 'true', clickable: at('clickable') === 'true',
        x: Math.round((left + right) / 2), y: Math.round((top + bottom) / 2), top, bottom });
    }
    return found;
  }

  find(what: string | RegExp, nodes = this.nodes()) {
    const is = (value: string) => (typeof what === 'string' ? value === what : value !== '' && what.test(value));
    return nodes.filter((n) => is(n.text) || is(n.label));
  }

  async see(what: string | RegExp, seconds = 30): Promise<Node> {
    let found: Node[] = [];
    await expect.poll(() => { found = this.find(what); return found.length; }, { timeout: seconds * 1_000, message: `${what} on the real phone` }).toBeGreaterThan(0);
    return found[found.length - 1];
  }

  async tap(what: string | RegExp, seconds = 30) {
    const node = await this.see(what, seconds);
    this.touch(node);
    await wait(0.7);
  }

  private touch(node: Node) {
    // Somebody may have picked the phone up.
    if (!this.shell('dumpsys window | grep mCurrentFocus').includes(REAL_APP)) throw new Error('Another app is in front on the real phone');
    this.shell(`input tap ${node.x} ${node.y}`);
  }

  /** Into the field with this label, or with this number among those on the screen. [instead] of what is there already. */
  async type(field: number | string, value: string, instead = false) {
    if (typeof field === 'string') await this.scrollTo(field);
    const at = () => {
      const all = this.nodes().filter((n) => n.field || n.label === field);
      // The label can be a part of its own that lies in the field.
      const label = all.find((n) => n.label === field);
      return typeof field === 'number' ? all.filter((n) => n.field).at(field)
        : label?.field ? label : all.find((n) => n.field && label && n.top <= label.y && label.y <= n.bottom);
    };
    await expect.poll(async () => {
      const node = at();
      if (!node) return false;
      if (node.focused) return true;
      this.touch(node);
      await wait(1);
      return at()?.focused ?? false;
    }, { timeout: 30_000 }).toBe(true);
    if (instead) {
      // Control and A, then delete.
      this.shell('input keycombination 113 29; input keyevent KEYCODE_DEL');
      await wait(0.5);
    }
    if (!/^[\w ,.:/?!'-]*$/.test(value)) throw new Error('This text can’t be typed');
    // Some keyboards put a space late, so that it lands in the next word.
    this.shell(value.split(' ').map((word) => `input text '${word.replace(/'/g, `'\\''`)}'`).join('; sleep 0.3; input keyevent KEYCODE_SPACE; sleep 0.3; '));
    await wait(0.7);
  }

  /** Only when the keyboard is open, because otherwise this leaves the screen. */
  async hideKeyboard() {
    if (/mInputShown=true/.test(this.shell('dumpsys input_method | grep mInputShown'))) this.shell('input keyevent KEYCODE_BACK');
    await wait(0.7);
  }

  async scrollTo(what: string | RegExp) {
    for (let i = 0; i < 8 && this.find(what).length === 0; i++) {
      this.shell('input swipe 600 2000 600 1200 400');
      await wait(0.7);
    }
    return this.see(what, 5);
  }

  /** No other app is touched, and the screen stays as it is. */
  openLink(link: string) { this.shell(`am start -a android.intent.action.VIEW -d '${link}' -p ${REAL_APP}`); }
  open() { this.shell(`am start -n ${REAL_APP}/chat.haydn.app.MainActivity`); }
  stop() { this.shell(`am force-stop ${REAL_APP}`); }

  /** Only the test copy: it starts without an account. */
  startOver() {
    this.shell(`pm clear ${REAL_APP}`);
    for (const p of ['POST_NOTIFICATIONS', 'RECORD_AUDIO', 'CAMERA']) this.shell(`pm grant ${REAL_APP} android.permission.${p}`);
  }

  /** Leaves a note for the test copy, or takes it away with null. Only a test build reads these. */
  leave(name: string, value: string | null) {
    const file = `/sdcard/Android/data/${REAL_APP}/files/${name}`;
    this.shell(value === null ? `rm -f ${file}` : `mkdir -p ${file.replace(/\/[^/]*$/, '')}; echo '${value}' > ${file}`);
  }

  async send(message: string) {
    await this.type(-1, message);
    await this.tap('Send message');
    await this.see(message);
  }

  keep(path: string) {
    writeFileSync(path, this.nodes().map((n) => n.text || n.label).filter(Boolean).join('\n')
      .replace(/([a-z]{3,8}\s+){11,}[a-z]{3,8}/g, '(words)'));
  }
}
