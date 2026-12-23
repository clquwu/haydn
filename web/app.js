import { arrange } from './arrange.js';
import { LinkError, PhoneChannel, UnreadableError, completeLink, eraseLink, finishErasing, loadLink, loadWaiting, pair, randomHex, saveLink, saveWaiting } from './channel.js';
import { Keeper, Outbox, Sender, dropExpired, tooLong, watch } from './messages.js';

const $ = (id) => document.getElementById(id);
const chats = new Map();
let order = [];
let current = null;
let channel = null;
/** When the next message disappears, by the phone's clock. */
let nextExpiry = Infinity;
const outbox = new Outbox();
const keeper = new Keeper(outbox, {
  load: () => loadWaiting(channel.link),
  save: async (messages) => { if (!channel.stopped) await saveWaiting(channel.link, messages); },
}, () => drawMessages());
const sender = new Sender(outbox, async (message) => {
  await channel.post('send', message);
  channel.wake();
}, () => {
  keeper.keep();
  drawMessages();
});
/** What is typed but not sent, by chat. */
const drafts = new Map();
/** Why the last message of a chat wasn't saved, if that chat wasn't open any more. */
const problems = new Map();
/** Other tabs of this browser start over when one of them links or unlinks it. */
const otherTabs = new BroadcastChannel('haydn-link');
otherTabs.addEventListener('message', () => location.reload());

function element(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text != null) node.textContent = text; // Never HTML: messages are written by other people.
  return node;
}

const time = (ms) => new Date(ms).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });

/** The list item of each chat, by chat ID. */
const rows = new Map();

function chatRow(id) {
  const button = element('button');
  button.type = 'button';
  button.addEventListener('click', () => openChat(id));
  const [title, unread, last] = [element('span'), element('span', 'unread'), element('span', 'last')];
  button.append(title, unread, last);
  const item = element('li');
  item.append(button);
  return { item, button, title, unread, last };
}

function drawChats() {
  const write = (node, text) => { if (node.textContent !== text) node.textContent = text; };
  const shown = order.filter((id) => chats.has(id));
  for (const id of rows.keys()) if (!chats.has(id)) rows.delete(id);
  const items = shown.map((id) => {
    const chat = chats.get(id);
    const last = chat.messages.at(-1);
    if (!rows.has(id)) rows.set(id, chatRow(id));
    const row = rows.get(id);
    if (id === current) row.button.setAttribute('aria-current', 'true');
    else row.button.removeAttribute('aria-current');
    write(row.title, chat.title);
    write(row.unread, chat.unread ? String(chat.unread) : '');
    row.unread.hidden = !chat.unread;
    write(row.last, last ? `${last.mine && !last.notice ? 'You: ' : ''}${last.text}` : 'No messages yet');
    return row.item;
  });
  const focused = document.activeElement;
  arrange($('chats'), items);
  // A chat that moved up or down loses the focus on its way.
  if (focused !== document.activeElement && focused.isConnected) focused.focus();
}

/** The list item of each message of the open chat, by message ID, with what it was made from. */
const drawn = new Map();
const threadChanged = watch();

function messageItem(chat, message) {
  const item = element('li', message.notice ? 'notice' : message.mine ? 'mine' : '');
  if (message.notice) { item.textContent = message.text; return item; }
  if (chat.group && !message.mine && message.sender) item.append(element('div', 'sender', message.sender));
  if (message.quote) item.append(element('div', 'quote', message.quote));
  item.append(element('div', '', message.text));
  if (message.attachment) item.append(element('div', 'meta', 'Open it on your phone'));
  item.append(element('div', 'meta', [time(message.at), message.status, message.reactions?.join(' ')].filter(Boolean).join(' · ')));
  if (message.failed) {
    const action = (label, run) => {
      const button = element('button', 'text', label);
      button.type = 'button';
      button.addEventListener('click', run);
      return button;
    };
    const { id } = message;
    // One at a time: sending a message while it is deleted would leave the phone with one that is gone here.
    const change = async (work, problem) => {
      again.disabled = remove.disabled = true;
      await work.catch(() => { $('problem').textContent = problem; });
      again.disabled = remove.disabled = false;
      drawMessages();
    };
    const again = action('Try again', async () => {
      await change(keeper.retry(id), 'This browser couldn’t save the message, so it wasn’t sent. Try again.');
      sender.run();
    });
    const remove = action('Delete', () => change(keeper.remove(id), 'This browser couldn’t delete the message. Try again.'));
    item.append(again, remove);
  }
  return item;
}

function drawMessages(stick) {
  const chat = chats.get(current);
  // Most news is about other chats.
  if (!threadChanged(chat, chat?.messages, outbox.version) && !stick) return;
  const list = $('messages');
  const atEnd = stick || list.scrollHeight - list.scrollTop - list.clientHeight < 80;
  $('title').textContent = chat?.title ?? 'Choose a chat';
  $('composer').hidden = !chat?.canSend;
  const waiting = chat ? outbox.of(current).map(({ id, text, at, state, status }) => (
    { id, mine: true, text, at, status, failed: state === 'failed' })) : [];
  const messages = [...(chat?.messages ?? []), ...waiting];
  const ids = new Set(messages.map((message) => message.id));
  for (const id of drawn.keys()) if (!ids.has(id)) drawn.delete(id);
  arrange(list, messages.map((message) => {
    const source = JSON.stringify(message);
    if (drawn.get(message.id)?.source !== source) drawn.set(message.id, { source, item: messageItem(chat, message) });
    return drawn.get(message.id).item;
  }));
  if (atEnd) list.scrollTop = list.scrollHeight;
}

/** Shows a chat, or none, with what was typed for it. */
function show(id) {
  if (current) drafts.set(current, $('message').value);
  if (id !== current) drawn.clear();
  current = id;
  $('message').value = drafts.get(id) ?? '';
  $('problem').textContent = problems.get(id) ?? '';
  problems.delete(id);
  $('app').classList.toggle('reading', id != null);
  drawChats();
  drawMessages(true);
}

function openChat(id) {
  show(id);
  channel.wake();
  if (!$('composer').hidden) $('message').focus();
}

function onUpdate(update) {
  if (update.type === 'sent') {
    outbox.answered(update.id, update.ok);
    keeper.keep();
    drawMessages();
  } else if (update.type === 'chats') {
    $('me').textContent = update.me || 'Haydn';
    order = update.order;
    for (const chat of update.chats) chats.set(chat.id, chat);
    outbox.update(update.chats, order, update.locked);
    keeper.keep();
    const existing = new Set(order);
    for (const id of chats.keys()) if (!existing.has(id)) chats.delete(id);
    const now = channel.now();
    // Until something is due, only the new chats can change when that is.
    nextExpiry = now < nextExpiry ? Math.min(nextExpiry, dropExpired(update.chats, now)) : dropExpired(chats.values(), now);
    if (current && !chats.has(current)) show(null);
    for (const id of drafts.keys()) if (!existing.has(id)) drafts.delete(id);
    drawChats();
    // Also when only other chats have news, because something in this one may just have expired.
    drawMessages();
  }
}

/** Takes everything off the screen and out of this browser. Neither has to wait for the phone or the server. */
async function forget(goodbye) {
  channel.stop();
  $('app').hidden = true;
  const [, erased] = await Promise.allSettled([
    goodbye && channel.post('bye', {}, 3_000),
    navigator.locks.request('haydn-linking', () => eraseLink(channel.link)),
  ]);
  if (erased.status === 'fulfilled') {
    otherTabs.postMessage('changed');
    return location.reload();
  }
  $('forgetProblem').textContent = 'This browser couldn’t delete its link and keys. Try again. If that doesn’t help, delete this site’s data in the browser’s settings.';
  askToForget();
}

function askToForget() {
  $('forgetDialog').returnValue = ''; // Escape would leave the last answer.
  $('forgetDialog').showModal();
}

/** Only the tab that holds the lock gets here. */
async function serve(link) {
  await completeLink(link).catch(() => {});
  await keeper.keep();
  await channel.run();
  // Stopped: the page is about to reload. Holding on to the lock until then keeps other tabs from starting.
  await new Promise(() => {});
}

function start(link) {
  $('link').hidden = true;
  $('app').hidden = false;
  $('connection').textContent = 'Connecting to your phone…';
  channel = new PhoneChannel(link, {
    onUpdate,
    onPhone: (reachable) => {
      const status = reachable ? 'Connected to your phone' : 'Can’t reach your phone. Open Haydn on it.';
      if ($('connection').textContent !== status) $('connection').textContent = status;
      if (!reachable) return;
      keeper.keep(); // Tries again if it failed before.
      sender.run();
    },
    onRemoved: () => forget(false),
    hidden: () => document.hidden,
  });
  // Two tabs would take each other's messages, so only one of them talks to the phone.
  navigator.locks.request('haydn-link', { ifAvailable: true }, (lock) => {
    if (lock) return serve(link);
    $('connection').textContent = 'Haydn is open in another tab.';
    // Not awaited here: that would wait for the lock from inside a request for it.
    navigator.locks.request('haydn-link', async () => {
      const latest = await loadLink();
      if (!latest) return location.reload();
      await serve(Object.assign(link, latest));
    });
  });
  addEventListener('online', () => channel.wake());
  document.addEventListener('visibilitychange', () => { if (!document.hidden) channel.wake(); });
  for (const type of ['pointerdown', 'keydown']) addEventListener(type, () => channel.used());
  // Take expired messages off the screen on time, even if the phone is away.
  setInterval(() => {
    if (channel.now() < nextExpiry) return;
    nextExpiry = dropExpired(chats.values(), channel.now());
    drawChats();
    drawMessages();
  }, 1_000);
}

$('linkForm').addEventListener('submit', async (event) => {
  event.preventDefault();
  const button = $('linkButton');
  button.disabled = true;
  $('linkStatus').textContent = 'Getting ready…';
  // Each try makes a device key. Another tab must not delete one that is about to be used, so deleting takes this lock too.
  await navigator.locks.request('haydn-linking', { ifAvailable: true }, async (lock) => {
    if (lock) await linkPhone();
    else $('linkStatus').textContent = 'Another tab is linking this browser. Go on there, or close it.';
  });
  button.disabled = false;
});

async function linkPhone() {
  try {
    if (await loadLink()) return location.reload();
    // The keys of earlier tries that came to nothing.
    await eraseLink().catch(() => {
      // Saving a new link would forget that they still have to go.
      throw new LinkError('This browser couldn’t delete the keys of an earlier try. Close other tabs with Haydn, reload this page, and try again.');
    });
    const link = await pair($('linkInput').value, $('deviceLabel').value, (id) => {
      $('linkStatus').textContent = `Now approve this browser on your phone. Its ID is ${id}.`;
    });
    $('linkInput').value = '';
    await saveLink(link).catch(async () => {
      // The phone has approved this browser already. After a goodbye it sends nothing here.
      await new PhoneChannel(link, {}).post('bye', {}, 10_000).catch(() => {});
      await eraseLink().catch(() => {});
      throw new LinkError('This browser couldn’t save its link. If your phone still lists this browser, remove it there. Then free some space, or leave private browsing, and try again.');
    });
    otherTabs.postMessage('changed');
    start(link);
  } catch (error) {
    $('linkStatus').textContent = error instanceof LinkError ? error.message : 'Something went wrong. Check your connection, then try again.';
  }
}

$('composer').addEventListener('submit', async (event) => {
  event.preventDefault();
  const field = $('message');
  if (field.readOnly) return; // The last message is still being saved.
  const chat = current;
  const text = field.value.trim();
  if (!text || !chat) return;
  if (tooLong(text, chats.get(chat)?.group)) {
    $('problem').textContent = 'This message is too long. Split it into shorter ones.';
    return;
  }
  $('problem').textContent = '';
  const id = randomHex(16);
  field.readOnly = true;
  try {
    await keeper.add(id, chat, text, Date.now());
  } catch (error) {
    const problem = error instanceof UnreadableError
      ? 'Your message wasn’t sent. This browser can’t open the unsent messages it saved earlier, and doesn’t replace them. Reload the page to try again. If that doesn’t help, unlink this browser, which deletes them, and link it again.'
      : 'This browser couldn’t save your message, so it wasn’t sent. Try again.';
    if (current === chat) $('problem').textContent = problem; else problems.set(chat, problem);
    return;
  } finally {
    field.readOnly = false;
  }
  drafts.delete(chat);
  // Another chat may be open by now, and stays as it is.
  if (current === chat) {
    field.value = '';
    drawMessages(true);
  }
  sender.run();
});
$('message').addEventListener('keydown', (event) => {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) { event.preventDefault(); $('composer').requestSubmit(); }
});
$('back').addEventListener('click', () => show(null));
$('forget').addEventListener('click', askToForget);
$('forgetDialog').addEventListener('close', () => {
  if ($('forgetDialog').returnValue === 'yes') forget(true);
  else if (channel.stopped) location.reload();
});

try {
  await navigator.locks.request('haydn-linking', { ifAvailable: true }, (lock) => lock && finishErasing());
  const link = await loadLink();
  if (link) start(link);
  else $('link').hidden = false;
} catch {
  // Linking again now would delete a link that may still be there, and messages waiting for the phone.
  $('linkStatus').textContent = 'This browser couldn’t read or delete what it saved. Reload the page to try again. If that doesn’t help, delete this site’s data in the browser’s settings.';
  $('linkButton').disabled = true;
  $('link').hidden = false;
}
