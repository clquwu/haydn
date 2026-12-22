import { PhoneChannel, eraseLink, loadLink, pair, randomHex, saveLink } from './channel.js';

const $ = (id) => document.getElementById(id);
const chats = new Map();
let order = [];
let current = null;
let channel = null;
/** Messages typed here that the phone has not confirmed yet: id -> {chat, text, at, tried, failed}. */
const outgoing = new Map();

function element(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text != null) node.textContent = text; // Never HTML: messages are written by other people.
  return node;
}

const time = (ms) => new Date(ms).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
const live = (message) => !message.expires || message.expires > Date.now();

function drawChats() {
  $('chats').replaceChildren(...order.filter((id) => chats.has(id)).map((id) => {
    const chat = chats.get(id);
    const last = chat.messages.filter(live).at(-1);
    const button = element('button');
    button.type = 'button';
    if (id === current) button.setAttribute('aria-current', 'true');
    button.append(element('span', '', chat.title));
    if (chat.unread) button.append(element('span', 'unread', chat.unread));
    button.append(element('span', 'last', last ? `${last.mine && !last.notice ? 'You: ' : ''}${last.text}` : 'No messages yet'));
    button.addEventListener('click', () => openChat(id));
    const item = element('li');
    item.append(button);
    return item;
  }));
}

function drawMessages(stick) {
  const chat = chats.get(current);
  const list = $('messages');
  const atEnd = stick || list.scrollHeight - list.scrollTop - list.clientHeight < 80;
  $('title').textContent = chat?.title ?? 'Choose a chat';
  $('composer').hidden = !chat?.canSend;
  const waiting = [...outgoing].filter(([, m]) => m.chat === current)
    .map(([id, m]) => ({ id, mine: true, text: m.text, at: m.at, status: m.failed ? 'Not sent' : 'Sending' }));
  list.replaceChildren(...[...(chat?.messages.filter(live) ?? []), ...(chat ? waiting : [])].map((message) => {
    const item = element('li', message.notice ? 'notice' : message.mine ? 'mine' : '');
    if (message.notice) { item.textContent = message.text; return item; }
    if (chat.group && !message.mine && message.sender) item.append(element('div', 'sender', message.sender));
    if (message.quote) item.append(element('div', 'quote', message.quote));
    item.append(element('div', '', message.text));
    if (message.attachment) item.append(element('div', 'meta', 'Open it on your phone'));
    const meta = [time(message.at), message.status, message.reactions?.join(' ')].filter(Boolean).join(' · ');
    item.append(element('div', 'meta', meta));
    return item;
  }));
  if (atEnd) list.scrollTop = list.scrollHeight;
}

function openChat(id) {
  current = id;
  $('app').classList.add('reading');
  drawChats();
  drawMessages(true);
  if (!$('composer').hidden) $('message').focus();
}

function onUpdate(update) {
  if (update.type === 'pong') return;
  if (update.type === 'bye') {
    // Removed on the phone: nothing may stay on the screen.
    channel.stop();
    eraseLink().finally(() => location.reload());
    return;
  }
  const touched = update.type !== 'chats' || !current || update.chats.some((chat) => chat.id === current) || !update.order.includes(current);
  if (update.type === 'chats') {
    $('me').textContent = update.me || 'Haydn';
    order = update.order;
    for (const chat of update.chats) {
      chats.set(chat.id, chat);
      for (const message of chat.messages) outgoing.delete(message.id);
    }
    for (const id of chats.keys()) if (!order.includes(id)) chats.delete(id);
    if (current && !chats.has(current)) { current = null; $('app').classList.remove('reading'); }
  } else if (update.type === 'sent' && !update.ok && outgoing.has(update.id)) {
    outgoing.get(update.id).failed = true;
  }
  drawChats();
  if (touched) drawMessages();
}

async function transmit(id) {
  const message = outgoing.get(id);
  message.tried = Date.now();
  // The phone ignores a repeated ID, so trying again can't send a message twice.
  await channel.post('send', { id, chat: message.chat, text: message.text }).catch(() => {});
}

function start(link) {
  $('link').hidden = true;
  $('app').hidden = false;
  $('connection').textContent = 'Connecting to your phone…';
  channel = new PhoneChannel(link, {
    onUpdate,
    onRestart: () => {},
    onPhone: (reachable) => {
      $('connection').textContent = reachable ? 'Connected to your phone' : 'Can’t reach your phone. Open Haydn on it.';
      if (reachable) for (const [id, m] of outgoing) if (!m.failed && Date.now() - m.tried > 8_000) transmit(id);
    },
  });
  // Two tabs would take each other's messages, so only one of them talks to the phone.
  navigator.locks.request('haydn-link', { ifAvailable: true }, (lock) => {
    if (lock) return channel.run();
    $('connection').textContent = 'Haydn is open in another tab.';
    // Not awaited here: that would wait for the lock from inside a request for it.
    navigator.locks.request('haydn-link', async () => {
      if (await loadLink()) await channel.run();
      else location.reload();
    });
  });
  // Take expired messages off the screen on time, even if the phone is away.
  setInterval(() => {
    let changed = false;
    for (const chat of chats.values()) {
      const kept = chat.messages.filter(live);
      if (kept.length !== chat.messages.length) { chat.messages = kept; changed = true; }
    }
    if (changed) { drawChats(); drawMessages(); }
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
    start(link);
  } catch (error) {
    $('linkStatus').textContent = /^coppice_|fetch/i.test(error.message) ? 'Something went wrong. Check your connection, then try again.' : error.message;
  } finally {
    button.disabled = false;
  }
});

$('composer').addEventListener('submit', (event) => {
  event.preventDefault();
  const text = $('message').value.trim();
  if (!text || !current) return;
  const id = randomHex(16);
  outgoing.set(id, { chat: current, text, at: Date.now(), tried: 0, failed: false });
  $('message').value = '';
  drawMessages(true);
  transmit(id);
});
$('message').addEventListener('keydown', (event) => {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) { event.preventDefault(); $('composer').requestSubmit(); }
});
$('back').addEventListener('click', () => { current = null; $('app').classList.remove('reading'); drawChats(); drawMessages(); });
$('forget').addEventListener('click', () => $('forgetDialog').showModal());
$('forgetDialog').addEventListener('close', async () => {
  if ($('forgetDialog').returnValue !== 'yes') return;
  await channel.post('bye').catch(() => {});
  channel.stop();
  await eraseLink();
  location.reload();
});

const saved = await loadLink().catch(() => null);
if (saved) start(saved);
else $('link').hidden = false;
