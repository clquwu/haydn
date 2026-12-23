import { arrange } from './arrange.js';
import { LinkError, PhoneChannel, completeLink, eraseLink, loadLink, loadWaiting, pair, randomHex, saveLink, saveWaiting } from './channel.js';
import { Outbox, dropExpired, tooLong } from './messages.js';

const $ = (id) => document.getElementById(id);
const chats = new Map();
let order = [];
let current = null;
let channel = null;
/** When the next message disappears, by the phone's clock. */
let nextExpiry = Infinity;
const outbox = new Outbox();
/** What is typed but not sent, by chat. */
const drafts = new Map();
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
    item.append(
      action('Try again', () => { outbox.retry(id); keepWaiting(); drawMessages(); transmit(id); }),
      action('Delete', () => { outbox.delete(id); keepWaiting(); drawMessages(); }),
    );
  }
  return item;
}

function drawMessages(stick) {
  const chat = chats.get(current);
  const list = $('messages');
  const atEnd = stick || list.scrollHeight - list.scrollTop - list.clientHeight < 80;
  $('title').textContent = chat?.title ?? 'Choose a chat';
  $('composer').hidden = !chat?.canSend;
  const waiting = chat ? outbox.of(current).map(({ id, text, at, state }) => (
    { id, mine: true, text, at, status: { waiting: 'Sending', failed: 'Not sent', sent: 'Sent' }[state], failed: state === 'failed' })) : [];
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
  $('problem').textContent = '';
  $('app').classList.toggle('reading', id != null);
  drawChats();
  drawMessages(true);
}

function openChat(id) {
  show(id);
  if (!$('composer').hidden) $('message').focus();
}

function onUpdate(update) {
  if (update.type === 'sent') {
    outbox.answered(update.id, update.ok);
    keepWaiting();
    drawMessages();
    // The phone's own copy usually follows at once. A chat that is busy may be past it already.
    if (update.ok) setTimeout(() => { outbox.delete(update.id); drawMessages(); }, 5_000);
  } else if (update.type === 'chats') {
    $('me').textContent = update.me || 'Haydn';
    order = update.order;
    for (const chat of update.chats) chats.set(chat.id, chat);
    outbox.update(update.chats, order);
    keepWaiting();
    const existing = new Set(order);
    for (const id of chats.keys()) if (!existing.has(id)) chats.delete(id);
    nextExpiry = dropExpired(chats.values(), channel.now());
    if (current && !chats.has(current)) show(null);
    for (const id of drafts.keys()) if (!existing.has(id)) drafts.delete(id);
    drawChats();
    if (update.chats.some((chat) => chat.id === current)) drawMessages();
  }
}

let saved = '[]';
let saving = Promise.resolve();

/** Saves the messages the phone has not taken yet, one save after the other. */
function keepWaiting() {
  saving = saving.then(async () => {
    const messages = outbox.toSave();
    if (channel.stopped || JSON.stringify(messages) === saved) return;
    await saveWaiting(channel.link, messages);
    saved = JSON.stringify(messages);
  }).catch(() => {}); // They still go out while this page is open.
}

async function transmit(id) {
  const message = outbox.get(id);
  message.tried = Date.now();
  try {
    // The phone ignores a repeated ID, so trying again can't send a message twice.
    await channel.post('send', { id, chat: message.chat, text: message.text });
  } catch (error) {
    if (!error.refused) return;
    outbox.answered(id, false);
    keepWaiting();
    drawMessages();
  }
}

/** Takes everything off the screen and out of this browser. Neither has to wait for the phone or the server. */
async function forget(goodbye) {
  channel.stop();
  $('app').hidden = true;
  await Promise.allSettled([
    goodbye && channel.post('bye', {}, 3_000),
    eraseLink().finally(() => otherTabs.postMessage('changed')),
  ]);
  location.reload();
}

/** Only the tab that holds the lock gets here. */
async function serve(link) {
  await completeLink(link).catch(() => {});
  outbox.restore(await loadWaiting(link).catch(() => []));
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
      if (reachable) for (const id of outbox.due(Date.now())) transmit(id);
    },
    onRemoved: () => forget(false),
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
  try {
    const link = await pair($('linkInput').value, $('deviceLabel').value, (id) => {
      $('linkStatus').textContent = `Now approve this browser on your phone. Its ID is ${id}.`;
    });
    $('linkInput').value = '';
    await saveLink(link);
    otherTabs.postMessage('changed');
    start(link);
  } catch (error) {
    $('linkStatus').textContent = error instanceof LinkError ? error.message : 'Something went wrong. Check your connection, then try again.';
  } finally {
    button.disabled = false;
  }
});

$('composer').addEventListener('submit', (event) => {
  event.preventDefault();
  const text = $('message').value.trim();
  if (!text || !current) return;
  if (tooLong(text, chats.get(current)?.group)) {
    $('problem').textContent = 'This message is too long. Split it into shorter ones.';
    return;
  }
  $('problem').textContent = '';
  const id = randomHex(16);
  outbox.add(id, current, text, Date.now());
  keepWaiting();
  $('message').value = '';
  drawMessages(true);
  transmit(id);
});
$('message').addEventListener('keydown', (event) => {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) { event.preventDefault(); $('composer').requestSubmit(); }
});
$('back').addEventListener('click', () => show(null));
$('forget').addEventListener('click', () => $('forgetDialog').showModal());
$('forgetDialog').addEventListener('close', () => { if ($('forgetDialog').returnValue === 'yes') forget(true); });

const link = await loadLink().catch(() => null);
if (link) start(link);
else $('link').hidden = false;
