use crate::packet::{item_id, ItemId, Lane, Packet, Part};
use crate::{Error, Result};
use coppice::{
    DeliveryConfig, DeliveryRegistration, Id, Outbound, Publication, QuotaAdmission, ReplicaLimits, ReplicaServer,
    SqliteReplicaStore, Transport as _,
};
use haydn_quil_client::node::Node;
use rusqlite::{params, Connection, OptionalExtension as _};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::path::Path;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Instant, SystemTime, UNIX_EPOCH};

/// The kinds of requests that an endpoint makes, see `handle_delivery_rpc` in the SDK.
const REGISTER: u8 = 0;
pub(crate) const PUT: u8 = 1;
/// Not one of the SDK's: a letter, see [`Chat::letters`].
const LETTER: u8 = 200;
/// On its way, a PUT that a locked phone tells its user about. Nodes can't see it.
pub(crate) const PUT_AND_ALERT: u8 = 201;
const FETCH: u8 = 2;
const FETCH_BATCH: u8 = 4;
const HEAD: u8 = 9;

pub(crate) const MINUTE: u64 = 60_000;
pub(crate) const DAY: u64 = 24 * 60 * MINUTE;
/// Nodes throw it away after 7 days, but some public ones had lost it after 4.
pub(crate) const SEND_AGAIN: u64 = 2 * DAY;
/// For this long, nodes that a chat left are still read. The other phone may have written there and be off since.
pub(crate) const READ_LEFT: u64 = 8 * DAY;
/// What a node takes from one sender.
const MOST_AN_HOUR: u64 = 120;
const MOST_BYTES_AN_HOUR: u64 = 2 * 1024 * 1024;
/// A node counts the address, the time and its own key too.
const NODE_ADDS: usize = 160;
/// A chat has one place on each node, because its messages get later from inbox to inbox.
const ALL_INBOXES: [u8; 1] = [0];
/// How often the inboxes of all days are read. Each is another connection, and what the other phone doesn't confirm comes again
/// in the inbox of a later day anyway.
const EVERYTHING_AGAIN: u64 = 3 * DAY;
/// Records this old are gone from Haydn servers too.
const FORGET_RECORDS: u64 = 90 * DAY;
/// Of one chat, in bytes. More than a whole record needs.
const MOST_PIECES: u64 = 32 * 1024 * 1024;
/// Letters that nobody has taken yet, of one letterbox.
const MOST_LETTERS: u64 = 64;
/// Of one record. That many don't fit into [`MOST_PIECES`] when they are as large as [`pack`](crate::packet::pack) makes them.
const MOST_PARTS: u16 = 1024;

#[derive(Clone, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub struct NodeName {
    /// `host:port`
    pub address: String,
    /// `Qm…`, so nobody else can answer for it.
    pub id: Option<String>,
}

impl NodeName {
    /// For what is remembered about it. A node that was set up anew at the same address has nothing of what the old one had.
    pub(crate) fn key(&self) -> String {
        format!("{} {}", self.address, self.id.as_deref().unwrap_or_default())
    }
}

/// Both phones have the same, except for `owner`.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Chat {
    /// All of these are hex.
    pub group: String,
    /// `DeliveryConfig`, which every delivery server of this chat gets too.
    pub config: String,
    /// 32 random bytes that the inboxes and their keys come from.
    pub secret: String,
    /// Whether this phone's user owns the chat.
    pub owner: bool,
    pub nodes: Vec<NodeName>,
    /// How many nodes should have each message.
    pub copies: usize,
    /// No chat but a letterbox: inboxes for what two phones tell each other outside of their chat, in any form. `group` is then
    /// just a name for it, and `config` is empty.
    #[serde(default)]
    pub letters: bool,
    /// Only the owner writes there, and nobody confirms anything. So it is sent again until the letterbox is forgotten, also
    /// when somebody else who knows the secret claims to have got it.
    #[serde(default)]
    pub one_way: bool,
}

impl Chat {
    pub(crate) fn id(&self) -> Result<Id> {
        id(&self.group)
    }

    /// Where this phone writes on a day, or where it reads.
    pub(crate) fn lane(&self, mine: bool, day: u64) -> Result<Lane> {
        Ok(Lane::new(&id(&self.secret)?, self.owner == mine, day))
    }
}

pub(crate) fn id(hex: &str) -> Result<Id> {
    let mut id = [0; 32];
    hex::decode_to_slice(hex, &mut id).map_err(|_| Error::Other("not 32 bytes of hex"))?;
    Ok(id)
}

/// What the phone's own store said to an endpoint.
#[derive(Debug, PartialEq, Eq)]
pub enum Reply {
    Done(Vec<u8>),
    /// Something is missing here. A Haydn server may have it from before the chat moved. If not, this is the answer.
    Incomplete(Vec<u8>),
    /// Not answered here at all.
    AskServer,
}

pub(crate) struct Item {
    pub id: ItemId,
    pub kind: u8,
    /// Whether it is worth waking somebody for.
    pub alerts: bool,
    /// Which nodes have it, and since when.
    pub nodes: BTreeMap<String, u64>,
}

pub(crate) struct Inner {
    pub db: Connection,
    /// By chat, only in memory.
    secrets: HashMap<Id, String>,
    replica: ReplicaServer<SqliteReplicaStore>,
    /// The second that the store was last told, because each time is a write.
    ticked: Option<u64>,
    /// Chats with something new since the last look that is worth waking somebody for.
    pub alerted: BTreeSet<Id>,
}

/// A connection is only for one chat and day, and has an identity of its own. So a node can't tell by it which inboxes
/// belong together. It still sees the phone's IP address.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub(crate) struct Line {
    pub node: NodeName,
    pub group: Id,
    pub day: u64,
}

pub struct Delivery {
    inner: Mutex<Inner>,
    /// With when each was last used.
    pub(crate) connections: Mutex<HashMap<Line, (Arc<Node>, Instant)>>,
    pub(crate) connecting: Mutex<HashMap<Line, Arc<tokio::sync::Mutex<()>>>>,
    pub(crate) away_until: Mutex<HashMap<NodeName, Instant>>,
    /// When nodes that a chat left are read again.
    pub(crate) left_again: Mutex<HashMap<(Id, NodeName), Instant>>,
    /// When the last day on a node is read again, and what time it was when it was last read at all.
    pub(crate) day_again: Mutex<HashMap<(Id, NodeName), (Instant, u64)>>,
    /// When the last look at all days of a chat began, so that one with a silent node doesn't take the turn of the others.
    pub(crate) everything_tried: Mutex<HashMap<Id, Instant>>,
    pub(crate) proxy: Mutex<Option<String>>,
    /// Counts the phone's networks. Whatever waits for an answer over an earlier one gives up.
    pub(crate) network: tokio::sync::watch::Sender<u64>,
    /// One of each at a time, so that a slow node doesn't hold up what is sent.
    pub(crate) reading: tokio::sync::Mutex<()>,
    pub(crate) sending: tokio::sync::Mutex<()>,
    clock: fn() -> u64,
}

fn system_clock() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |time| time.as_millis() as u64)
}

impl Delivery {
    /// Keeps its files in `folder`, which has to exist. The secrets of its chats aren't in there, because the files
    /// aren't encrypted: `secrets` has them by chat. A chat without one waits for [`Self::set_chat`].
    pub fn open(folder: &Path, secrets: &HashMap<String, String>) -> Result<Self> {
        Self::open_with_clock(folder, secrets, system_clock)
    }

    pub fn open_with_clock(folder: &Path, secrets: &HashMap<String, String>, clock: fn() -> u64) -> Result<Self> {
        let db = Connection::open(folder.join("quilibrium.sqlite"))?;
        db.pragma_update(None, "journal_mode", "WAL")?;
        db.pragma_update(None, "synchronous", "FULL")?;
        db.pragma_update(None, "secure_delete", true)?;
        db.execute_batch(
            "CREATE TABLE IF NOT EXISTS chats(grp BLOB PRIMARY KEY, body TEXT NOT NULL, last_time INTEGER NOT NULL DEFAULT 0);
             CREATE TABLE IF NOT EXISTS outgoing(sequence INTEGER PRIMARY KEY, grp BLOB NOT NULL, item BLOB NOT NULL, kind INTEGER NOT NULL,
                 body BLOB NOT NULL, nodes TEXT NOT NULL DEFAULT '{}', UNIQUE(grp, item));
             CREATE TABLE IF NOT EXISTS pieces(grp BLOB NOT NULL, item BLOB NOT NULL, position INTEGER NOT NULL, total INTEGER NOT NULL,
                 body BLOB NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(grp, item, position));
             CREATE TABLE IF NOT EXISTS got(grp BLOB NOT NULL, item BLOB NOT NULL, at INTEGER NOT NULL, told INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(grp, item));
             CREATE TABLE IF NOT EXISTS places(grp BLOB NOT NULL, node TEXT NOT NULL, inbox BLOB NOT NULL, next INTEGER NOT NULL, PRIMARY KEY(grp, node, inbox));
             CREATE TABLE IF NOT EXISTS left_nodes(grp BLOB NOT NULL, address TEXT NOT NULL, id TEXT NOT NULL, since INTEGER NOT NULL, PRIMARY KEY(grp, address, id));
             CREATE TABLE IF NOT EXISTS read_everything(grp BLOB NOT NULL, node TEXT NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(grp, node));
             CREATE TABLE IF NOT EXISTS sent(node TEXT NOT NULL, at INTEGER NOT NULL, bytes INTEGER NOT NULL);
             CREATE INDEX IF NOT EXISTS sent_to ON sent(node, at);
             CREATE TABLE IF NOT EXISTS letters(sequence INTEGER PRIMARY KEY AUTOINCREMENT, grp BLOB NOT NULL, item BLOB NOT NULL, body BLOB NOT NULL, UNIQUE(grp, item));
             CREATE TABLE IF NOT EXISTS news(grp BLOB PRIMARY KEY, count INTEGER NOT NULL);",
        )?;
        if db.prepare("SELECT alerts FROM outgoing").is_err() {
            db.execute("ALTER TABLE outgoing ADD COLUMN alerts INTEGER NOT NULL DEFAULT 0", [])?;
        }
        // The first test versions wrote them there.
        db.execute("UPDATE chats SET body = json_set(body, '$.secret', '') WHERE json_extract(body, '$.secret') != ''", [])?;
        let secrets = secrets.iter().map(|(group, secret)| Ok((id(group)?, secret.clone()))).collect::<Result<_>>()?;
        let store = SqliteReplicaStore::open(folder.join("records.sqlite"))?;
        Ok(Self {
            inner: Mutex::new(Inner { db, secrets, replica: ReplicaServer::new(store, QuotaAdmission, ReplicaLimits::default()), ticked: None, alerted: Default::default() }),
            connections: Default::default(),
            connecting: Default::default(),
            away_until: Default::default(),
            left_again: Default::default(),
            day_again: Default::default(),
            everything_tried: Default::default(),
            proxy: Default::default(),
            network: Default::default(),
            reading: Default::default(),
            sending: Default::default(),
            clock,
        })
    }

    pub(crate) fn now(&self) -> u64 {
        (self.clock)()
    }

    pub(crate) fn inner(&self) -> MutexGuard<'_, Inner> {
        // Every change is one transaction, so there is nothing half done after a panic.
        self.inner.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// From now on, `chat` goes over these nodes. Calling it again changes them, and what only lies on others is sent again.
    pub fn set_chat(&self, chat: &Chat) -> Result<()> {
        let group = chat.id()?;
        id(&chat.secret)?;
        if chat.nodes.is_empty() || chat.copies == 0 {
            return Err(Error::Other("a chat needs a node"));
        }
        let config = if chat.letters { None } else {
            let config = hex::decode(&chat.config).map_err(|_| Error::Other("not hex"))?;
            Some(DeliveryConfig::from_service_bytes(&config)?)
        };
        if config.as_ref().is_some_and(|config| config.group != group) {
            return Err(Error::Other("the settings of another chat"));
        }
        let mut inner = self.inner();
        let known = inner.chats()?.into_iter().find(|known| known.group == chat.group);
        if known.as_ref() == Some(chat) {
            return Ok(());
        }
        if known.as_ref().is_some_and(|known| known.letters != chat.letters) {
            return Err(Error::Other("a chat is no letterbox"));
        }
        if let Some(config) = config {
            inner.replica.configure(&config)?;
        }
        let body = serde_json::to_string(&Chat { secret: String::new(), ..chat.clone() }).map_err(|_| Error::Other("can't be written"))?;
        let waiting = inner.outgoing(group)?;
        let before = known.map_or(Vec::new(), |known| known.nodes);
        let now = self.now();
        let work = inner.db.transaction()?;
        for node in before.iter().filter(|node| !chat.nodes.contains(node)) {
            let id = node.id.as_deref().unwrap_or_default();
            work.execute("INSERT OR REPLACE INTO left_nodes(grp, address, id, since) VALUES(?1, ?2, ?3, ?4)", params![group, node.address, id, now])?;
        }
        for node in &chat.nodes {
            let id = node.id.as_deref().unwrap_or_default();
            work.execute("DELETE FROM left_nodes WHERE grp = ?1 AND address = ?2 AND id = ?3", params![group, node.address, id])?;
        }
        work.execute(
            "INSERT INTO chats(grp, body) VALUES(?1, ?2) ON CONFLICT(grp) DO UPDATE SET body = excluded.body",
            params![group, body],
        )?;
        for item in waiting {
            only_on(&work, group, item, |on, _| chat.nodes.iter().any(|node| node.key() == on))?;
        }
        work.commit()?;
        inner.secrets.insert(group, chat.secret.clone());
        Ok(())
    }

    /// Also deletes its records. Nodes throw theirs away after a week.
    pub fn forget_chat(&self, group: &str) -> Result<()> {
        let group = id(group)?;
        let mut inner = self.inner();
        // First, so that a chat whose records can't be deleted now is still known and gets another try.
        inner.replica.collect(group, &[], 0)?;
        let work = inner.db.transaction()?;
        for table in ["chats", "outgoing", "pieces", "got", "places", "left_nodes", "read_everything", "news", "letters"] {
            work.execute(&format!("DELETE FROM {table} WHERE grp = ?1"), [group])?;
        }
        work.commit()?;
        inner.secrets.remove(&group);
        drop(inner);
        self.connections.lock().unwrap().retain(|line, _| line.group != group);
        Ok(())
    }

    pub fn chats(&self) -> Result<Vec<Chat>> {
        self.inner().chats()
    }

    /// Answers a request of the chat's endpoint, without a network. What it adds is sent by the next [`Self::sync`].
    pub fn exchange(&self, group: &str, request: &[u8]) -> Result<Reply> {
        let group = id(group)?;
        let now = self.now();
        let mut inner = self.inner();
        inner.tick(now)?;
        let (kind, body) = open_request(request).ok_or(Error::Other("not a request"))?;
        match kind {
            PUT => {
                // From this phone's own endpoint, so there is nobody to check.
                let record = Publication::from_outbound(&Outbound::from_bytes(body)?)?;
                if record.group != group {
                    return Err(Error::Other("a record of another chat"));
                }
                // First, because what the endpoint hears was refused must not go out. If this is cut off in between, the
                // endpoint tries again.
                match inner.replica.ingest(record) {
                    Ok(_) | Err(coppice::Error::Replay) => (),
                    Err(error) => return Err(error.into()),
                }
                inner.queue(group, kind, body)?;
                Ok(Reply::Done(done()))
            }
            REGISTER => {
                let registration = DeliveryRegistration::from_bytes(body)?;
                match inner.replica.register(&registration) {
                    Ok(()) => (),
                    // A newer one came from the other phone, which would never confirm this one.
                    Err(coppice::Error::Conflict) => return Ok(Reply::Done(done())),
                    Err(error) => return Err(error.into()),
                }
                inner.queue(group, kind, body)?;
                Ok(Reply::Done(done()))
            }
            _ => match inner.replica.handle(request) {
                Ok(reply) if is_complete(kind, &reply) => Ok(Reply::Done(reply)),
                Ok(reply) => Ok(Reply::Incomplete(reply)),
                Err(coppice::Error::Storage(why)) => Err(coppice::Error::Storage(why).into()),
                Err(_) => Ok(Reply::AskServer),
            },
        }
    }

    /// What the chat just wrote is a message or a call. The other phone may be locked and hear of it only from the nodes.
    pub fn alert(&self, group: &str) -> Result<()> {
        self.inner().db.execute("UPDATE outgoing SET alerts = 1 WHERE grp = ?1 AND kind = ?2 AND nodes = '{}'", params![id(group)?, PUT])?;
        Ok(())
    }

    /// Puts a letter into a letterbox. The next [`Self::send`] brings it to the nodes. The same one again changes nothing.
    pub fn post(&self, group: &str, letter: &[u8]) -> Result<()> {
        let group = id(group)?;
        let mut inner = self.inner();
        if !inner.chats()?.iter().any(|chat| chat.letters && chat.id().is_ok_and(|id| id == group)) {
            return Err(Error::Other("not a letterbox"));
        }
        inner.queue(group, LETTER, letter)
    }

    /// What came in, oldest first, each with its number. No later one has the same or a lower number. It stays until [`Self::took`].
    pub fn letters(&self, group: &str) -> Result<Vec<(u64, Vec<u8>)>> {
        let inner = self.inner();
        let mut find = inner.db.prepare_cached("SELECT sequence, body FROM letters WHERE grp = ?1 ORDER BY sequence")?;
        let rows = find.query_map([id(group)?], |row| Ok((row.get(0)?, row.get(1)?)))?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    /// All up to this number.
    pub fn took(&self, group: &str, number: u64) -> Result<()> {
        self.inner().db.execute("DELETE FROM letters WHERE grp = ?1 AND sequence <= ?2", params![id(group)?, number])?;
        Ok(())
    }

    /// The request that tells a Haydn server who can write in this chat now. One that was set up over nodes never told it.
    pub fn registration(&self, group: &str) -> Result<Option<Vec<u8>>> {
        use coppice::ReplicaStore as _;
        let registration = self.inner().replica.storage().registration(id(group)?)?;
        Ok(registration.map(|registration| make_request(REGISTER, &registration.to_bytes())))
    }

    /// Requests that bring a Haydn server what no node took, oldest first. Tell [`Self::handed_over`] when it has them.
    /// With `all`, also what the other phone hasn't confirmed: for a chat that stops, because its nodes forget it after a week.
    pub fn for_server(&self, group: &str, all: bool) -> Result<Vec<Vec<u8>>> {
        use coppice::ReplicaStore as _;
        let group = id(group)?;
        let inner = self.inner();
        let left: Vec<Item> = inner.outgoing(group)?.into_iter().filter(|item| (all || item.nodes.is_empty()) && item.kind == PUT).collect();
        if left.is_empty() {
            return Ok(Vec::new());
        }
        // The server may not know yet who can write in this chat now.
        let registration = inner.replica.storage().registration(group)?;
        let first = registration.map(|registration| make_request(REGISTER, &registration.to_bytes()));
        let left = left.iter().map(|item| Ok(make_request(PUT, &inner.body(group, item)?)));
        first.into_iter().map(Ok).chain(left).collect()
    }

    /// Whether something waits that no node took yet.
    pub fn is_waiting(&self, group: &str) -> Result<bool> {
        Ok(self.inner().outgoing(id(group)?)?.iter().any(|item| item.nodes.is_empty()))
    }

    /// The chat's endpoint has read its messages since a round said that there are `count` new ones.
    pub fn was_read(&self, group: &str, count: u64) -> Result<()> {
        self.inner().db.execute("DELETE FROM news WHERE grp = ?1 AND count <= ?2", params![id(group)?, count])?;
        Ok(())
    }

    pub fn handed_over(&self, group: &str, request: &[u8]) -> Result<()> {
        let (kind, body) = open_request(request).ok_or(Error::Other("not a request"))?;
        self.inner().db.execute("DELETE FROM outgoing WHERE grp = ?1 AND item = ?2", params![id(group)?, item_id(kind, body)])?;
        Ok(())
    }
}

impl Inner {
    pub fn chats(&self) -> Result<Vec<Chat>> {
        let mut find = self.db.prepare_cached("SELECT body FROM chats ORDER BY grp")?;
        let rows = find.query_map([], |row| row.get::<_, String>(0))?;
        rows.map(|row| {
            let mut chat: Chat = serde_json::from_str(&row?).map_err(|_| Error::Other("a chat can't be read"))?;
            chat.secret = self.secrets.get(&chat.id()?).cloned().unwrap_or_default();
            Ok(chat)
        })
        .collect()
    }

    /// Nodes that a chat used until a few days ago.
    pub fn left_nodes(&self, group: Id, now: u64) -> Result<Vec<NodeName>> {
        let mut find = self.db.prepare_cached("SELECT address, id FROM left_nodes WHERE grp = ?1 AND since > ?2")?;
        let rows = find.query_map(params![group, now.saturating_sub(READ_LEFT)], |row| {
            Ok(NodeName { address: row.get(0)?, id: Some(row.get(1)?).filter(|id: &String| !id.is_empty()) })
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    /// The store only goes forward. A clock that was set back must not stop the chat.
    fn tick(&mut self, now: u64) -> Result<()> {
        use coppice::ReplicaStore as _;
        let known = match self.ticked {
            Some(ticked) if now / 1000 <= ticked => return Ok(()),
            Some(ticked) => ticked,
            None => self.replica.storage().retention_clock()?,
        };
        let next = known.max(now / 1000);
        self.replica.tick(next)?;
        self.ticked = Some(next);
        Ok(())
    }

    fn queue(&mut self, group: Id, kind: u8, body: &[u8]) -> Result<()> {
        self.db.execute(
            "INSERT OR IGNORE INTO outgoing(grp, item, kind, body) VALUES(?1, ?2, ?3, ?4)",
            params![group, item_id(kind, body), kind, body],
        )?;
        Ok(())
    }

    /// Everything that the other phone hasn't confirmed, oldest first. [`Self::body`] has what is in it.
    pub fn outgoing(&self, group: Id) -> Result<Vec<Item>> {
        let mut find = self.db.prepare_cached("SELECT item, kind, nodes, alerts FROM outgoing WHERE grp = ?1 ORDER BY sequence")?;
        let rows = find.query_map([group], |row| {
            Ok(Item {
                id: row.get(0)?,
                kind: row.get(1)?,
                nodes: serde_json::from_str(&row.get::<_, String>(2)?).unwrap_or_default(),
                alerts: row.get(3)?,
            })
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub fn body(&self, group: Id, item: &Item) -> Result<Vec<u8>> {
        let mut find = self.db.prepare_cached("SELECT body FROM outgoing WHERE grp = ?1 AND item = ?2")?;
        Ok(find.query_row(params![group, item.id], |row| row.get(0))?)
    }

    /// What has been on a node for so long that it is about to throw it away goes there again. So does what is there
    /// since a time that is still to come: the phone's clock was set back, and nobody knows for how long it really was.
    pub fn send_old_again(&mut self, group: Id, now: u64) -> Result<()> {
        let waiting = self.outgoing(group)?;
        let work = self.db.transaction()?;
        for item in waiting {
            only_on(&work, group, item, |_, since| (now.saturating_sub(SEND_AGAIN)..=now).contains(&since))?;
        }
        Ok(work.commit()?)
    }

    pub fn stored(&mut self, group: Id, node: &str, items: &[ItemId], told: &[ItemId], now: u64) -> Result<()> {
        let work = self.db.transaction()?;
        for item in items {
            let nodes: Option<String> = work
                .query_row("SELECT nodes FROM outgoing WHERE grp = ?1 AND item = ?2", params![group, item], |row| row.get(0))
                .optional()?;
            let Some(nodes) = nodes else { continue };
            let mut nodes: BTreeMap<String, u64> = serde_json::from_str(&nodes).unwrap_or_default();
            nodes.insert(node.to_string(), now);
            work.execute(
                "UPDATE outgoing SET nodes = ?3 WHERE grp = ?1 AND item = ?2",
                params![group, item, serde_json::to_string(&nodes).unwrap_or_default()],
            )?;
        }
        for item in told {
            work.execute("UPDATE got SET told = ?3 WHERE grp = ?1 AND item = ?2", params![group, item, now])?;
        }
        Ok(work.commit()?)
    }

    /// Items to confirm to the other phone, and since when the first of them waits.
    pub fn to_confirm(&self, group: Id) -> Result<(Vec<ItemId>, Option<u64>)> {
        let mut find = self.db.prepare_cached("SELECT item, at FROM got WHERE grp = ?1 AND told = 0 ORDER BY at LIMIT 200")?;
        let rows = find.query_map([group], |row| Ok((row.get(0)?, row.get(1)?)))?.collect::<rusqlite::Result<Vec<(ItemId, u64)>>>()?;
        Ok((rows.iter().map(|(item, _)| *item).collect(), rows.first().map(|(_, at)| *at)))
    }

    /// Never the same twice, and never back, because the other phone goes on from the last one it saw. With the one before.
    pub fn next_time(&self, group: Id, now: u64) -> Result<(u64, u64)> {
        let before: u64 = self.db.prepare_cached("SELECT last_time FROM chats WHERE grp = ?1")?.query_row([group], |row| row.get(0))?;
        let next = now.max(before + 1);
        self.db.prepare_cached("UPDATE chats SET last_time = ?2 WHERE grp = ?1")?.execute(params![group, next])?;
        Ok((next, before))
    }

    /// For one that no node took.
    pub fn take_time_back(&self, group: Id, time: u64, before: u64) -> Result<()> {
        self.db.prepare_cached("UPDATE chats SET last_time = ?3 WHERE grp = ?1 AND last_time = ?2")?.execute(params![group, time, before])?;
        Ok(())
    }

    /// Counts a message for a node, or says no. A node takes only so many from one sender, and because each chat has a
    /// sender of its own here, this phone has to keep to that itself. Letters leave half of it to the chats.
    pub fn may_send(&self, node: &str, letters: bool, bytes: usize, now: u64) -> Result<bool> {
        self.db.prepare_cached("DELETE FROM sent WHERE at <= ?1")?.execute([now.saturating_sub(60 * MINUTE)])?;
        // The clock was set back, and nobody knows how long ago that really was.
        self.db.prepare_cached("UPDATE sent SET at = ?1 WHERE at > ?1")?.execute([now])?;
        let bytes = bytes + NODE_ADDS;
        let (count, sum): (u64, u64) = self
            .db
            .prepare_cached("SELECT count(*), coalesce(sum(bytes), 0) FROM sent WHERE node = ?1")?
            .query_row([node], |row| Ok((row.get(0)?, row.get(1)?)))?;
        let part = if letters { 2 } else { 1 };
        if count >= MOST_AN_HOUR / part || sum + bytes as u64 > MOST_BYTES_AN_HOUR / part {
            return Ok(false);
        }
        self.db.prepare_cached("INSERT INTO sent(node, at, bytes) VALUES(?1, ?2, ?3)")?.execute(params![node, now, bytes])?;
        Ok(true)
    }

    pub fn place(&self, group: Id, node: &str) -> Result<u64> {
        let next = self
            .db
            .prepare_cached("SELECT next FROM places WHERE grp = ?1 AND node = ?2 AND inbox = ?3")?
            .query_row(params![group, node, ALL_INBOXES], |row| row.get(0))
            .optional()?;
        Ok(next.unwrap_or(0))
    }

    pub fn set_place(&self, group: Id, node: &str, next: u64) -> Result<()> {
        self.db.execute("INSERT OR REPLACE INTO places(grp, node, inbox, next) VALUES(?1, ?2, ?3, ?4)", params![group, node, ALL_INBOXES, next])?;
        Ok(())
    }

    pub fn is_time_for_everything(&self, group: Id, node: &str, now: u64) -> Result<bool> {
        // Also after the clock was set back.
        Ok(self.last_look(group, node)?.is_none_or(|at| !(at..at + EVERYTHING_AGAIN).contains(&now)))
    }

    /// When everything was read there. In a letterbox that goes one way, each look counts.
    pub fn last_look(&self, group: Id, node: &str) -> Result<Option<u64>> {
        let mut find = self.db.prepare_cached("SELECT at FROM read_everything WHERE grp = ?1 AND node = ?2")?;
        Ok(find.query_row(params![group, node], |row| row.get(0)).optional()?)
    }

    pub fn read_everything(&self, group: Id, node: &str, now: u64) -> Result<()> {
        self.db.execute("INSERT OR REPLACE INTO read_everything(grp, node, at) VALUES(?1, ?2, ?3)", params![group, node, now])?;
        Ok(())
    }

    /// How much came in that the chat's endpoint may not have read yet. Kept here, because the app can be closed before that.
    pub fn news(&self, group: Id) -> Result<Option<u64>> {
        Ok(self.db.query_row("SELECT count FROM news WHERE grp = ?1", [group], |row| row.get(0)).optional()?)
    }

    pub fn take_in(&mut self, chat: &Chat, packet: Packet, now: u64) -> Result<()> {
        let group = chat.id()?;
        self.tick(now)?;
        for item in packet.got.into_iter().filter(|_| !chat.one_way) {
            self.db.execute("DELETE FROM outgoing WHERE grp = ?1 AND item = ?2", params![group, item])?;
        }
        // Added up once: a packet can have thousands of small parts, and there can be as many of them here.
        let mut stored = None;
        for mut part in packet.parts {
            let alerts = part.kind == PUT_AND_ALERT;
            if alerts {
                part.kind = PUT;
            }
            let had: Option<u64> = self
                .db
                .query_row("SELECT told FROM got WHERE grp = ?1 AND item = ?2", params![group, part.item], |row| row.get(0))
                .optional()?;
            if let Some(told) = had {
                // The other phone sends it again, so it never heard that this one has it. Right after the first time, it
                // is only the copy from another node.
                if !chat.one_way && told != 0 && told + DAY < now {
                    self.db.execute("UPDATE got SET told = 0, at = ?3 WHERE grp = ?1 AND item = ?2", params![group, part.item, now])?;
                }
                continue;
            }
            let (item, kind) = (part.item, part.kind);
            let Some(body) = self.complete(group, part, now, &mut stored)? else { continue };
            let added = item_id(kind, &body) == item && self.add(group, chat.letters, kind, &body)?;
            if self.db.execute("DELETE FROM pieces WHERE grp = ?1 AND item = ?2", params![group, item])? > 0 {
                stored = None;
            }
            // Rubbish leaves nothing behind, or there would be no end to it.
            if !added {
                continue;
            }
            if alerts {
                self.alerted.insert(group);
            }
            let told = if chat.one_way { now } else { 0 };
            self.db.execute("INSERT OR IGNORE INTO got(grp, item, at, told) VALUES(?1, ?2, ?3, ?4)", params![group, item, now, told])?;
        }
        Ok(())
    }

    fn complete(&mut self, group: Id, part: Part, now: u64, stored: &mut Option<u64>) -> Result<Option<Vec<u8>>> {
        if part.total == 1 {
            return Ok(Some(part.bytes));
        }
        if part.total > MOST_PARTS {
            return Ok(None);
        }
        const SIZE: &str = "coalesce(sum(length(body) + 4096), 0)";
        let before = match *stored {
            Some(size) => size,
            None => self.db.prepare_cached(&format!("SELECT {SIZE} FROM pieces WHERE grp = ?1"))?.query_row([group], |row| row.get(0))?,
        };
        let new = self.db.prepare_cached("INSERT OR IGNORE INTO pieces(grp, item, position, total, body, at) VALUES(?1, ?2, ?3, ?4, ?5, ?6)")?.execute(
            params![group, part.item, part.index, part.total, part.bytes, now],
        )?;
        let mut size = before + if new > 0 { part.bytes.len() as u64 + 4096 } else { 0 };
        // The chat's own quota only counts whole records. The oldest unfinished ones go first, and some more of them than
        // needed, so that not every part has to look for them.
        if size > MOST_PIECES {
            let others: Vec<(ItemId, u64)> = self
                .db
                .prepare(&format!("SELECT item, {SIZE} FROM pieces WHERE grp = ?1 AND item != ?2 GROUP BY item ORDER BY min(at), min(rowid)"))?
                .query_map(params![group, part.item], |row| Ok((row.get(0)?, row.get(1)?)))?
                .collect::<rusqlite::Result<_>>()?;
            for (item, bytes) in others {
                if size <= MOST_PIECES / 4 * 3 {
                    break;
                }
                self.db.execute("DELETE FROM pieces WHERE grp = ?1 AND item = ?2", params![group, item])?;
                size -= bytes;
            }
            if size > MOST_PIECES {
                self.db.execute("DELETE FROM pieces WHERE grp = ?1", [group])?;
                *stored = Some(0);
                return Ok(None);
            }
        }
        *stored = Some(size);
        let of_item = params![group, part.item, part.total];
        let have: u64 = self.db.query_row("SELECT count(*) FROM pieces WHERE grp = ?1 AND item = ?2 AND total = ?3", of_item, |row| row.get(0))?;
        if have < part.total.into() {
            return Ok(None);
        }
        let mut find = self.db.prepare_cached("SELECT body FROM pieces WHERE grp = ?1 AND item = ?2 AND total = ?3 ORDER BY position")?;
        let pieces = find.query_map(of_item, |row| row.get::<_, Vec<u8>>(0))?.collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(Some(pieces.concat()))
    }

    /// False for a record that makes no sense. The endpoint checks who wrote it.
    fn add(&mut self, group: Id, letters: bool, kind: u8, body: &[u8]) -> Result<bool> {
        // Before it is there, so that nothing can come in without it.
        self.db.execute("INSERT INTO news(grp, count) VALUES(?1, 1) ON CONFLICT(grp) DO UPDATE SET count = count + 1", [group])?;
        let added = if letters { self.keep_letter(group, kind, body) } else { self.ingest(group, kind, body) };
        if !matches!(added, Ok(Some(true))) {
            self.db.execute("UPDATE news SET count = count - 1 WHERE grp = ?1", [group])?;
            self.db.execute("DELETE FROM news WHERE grp = ?1 AND count = 0", [group])?;
        }
        Ok(added?.is_some())
    }

    /// Whether it is new, or `None` for a record that makes no sense.
    fn keep_letter(&mut self, group: Id, kind: u8, body: &[u8]) -> Result<Option<bool>> {
        let waiting: u64 = self.db.query_row("SELECT count(*) FROM letters WHERE grp = ?1", [group], |row| row.get(0))?;
        if kind != LETTER {
            return Ok(None);
        }
        // Not the letter's fault. Reading stops here, and goes on at the same place once some were taken.
        if waiting >= MOST_LETTERS {
            return Err(Error::Other("the letterbox is full"));
        }
        self.db.execute("INSERT OR IGNORE INTO letters(grp, item, body) VALUES(?1, ?2, ?3)", params![group, item_id(kind, body), body])?;
        Ok(Some(true))
    }

    fn ingest(&mut self, group: Id, kind: u8, body: &[u8]) -> Result<Option<bool>> {
        let added = match kind {
            PUT => match Outbound::from_bytes(body).and_then(|record| Publication::from_outbound(&record)) {
                Ok(record) if record.group == group => self.replica.ingest(record),
                _ => return Ok(None),
            },
            REGISTER => match DeliveryRegistration::from_bytes(body) {
                Ok(registration) => self.replica.register(&registration).map(|()| true),
                Err(_) => return Ok(None),
            },
            _ => return Ok(None),
        };
        match added {
            Ok(new) => Ok(Some(new)),
            // This phone has it already.
            Err(coppice::Error::Replay) => Ok(Some(false)),
            Err(error @ (coppice::Error::Storage(_) | coppice::Error::Limit)) => Err(error.into()),
            Err(_) => Ok(None),
        }
    }

    pub fn clean_up(&mut self, now: u64) -> Result<()> {
        self.db.execute("DELETE FROM got WHERE told != 0 AND told < ?1", [now.saturating_sub(30 * DAY)])?;
        self.db.execute("DELETE FROM pieces WHERE at < ?1", [now.saturating_sub(30 * DAY)])?;
        let left = [now.saturating_sub(READ_LEFT)];
        self.db.execute("DELETE FROM places WHERE (grp, node) IN (SELECT grp, address || ' ' || id FROM left_nodes WHERE since <= ?1)", left)?;
        self.db.execute("DELETE FROM read_everything WHERE (grp, node) IN (SELECT grp, address || ' ' || id FROM left_nodes WHERE since <= ?1)", left)?;
        self.db.execute("DELETE FROM left_nodes WHERE since <= ?1", left)?;
        self.tick(now)?;
        for chat in self.chats()?.into_iter().filter(|chat| !chat.letters) {
            self.replica.collect(chat.id()?, &[], FORGET_RECORDS / 1000)?;
        }
        Ok(())
    }
}

/// Forgets the other nodes that have `item`, so that it is sent again.
fn only_on(db: &Connection, group: Id, item: Item, stays: impl Fn(&str, u64) -> bool) -> Result<()> {
    let mut nodes = item.nodes;
    let had = nodes.len();
    nodes.retain(|node, since| stays(node, *since));
    if nodes.len() < had {
        db.execute(
            "UPDATE outgoing SET nodes = ?3 WHERE grp = ?1 AND item = ?2",
            params![group, item.id, serde_json::to_string(&nodes).unwrap_or_default()],
        )?;
    }
    Ok(())
}

/// `length (4) | kind (1) | length (4) | body | zeros up to a multiple of 128`, the SDK's format.
fn open_request(request: &[u8]) -> Option<(u8, &[u8])> {
    let number = |at: usize| Some(u32::from_be_bytes(request.get(at..at + 4)?.try_into().ok()?) as usize);
    let body = request.get(9..number(5)?.checked_add(9)?)?;
    (number(0)? == body.len() + 5).then_some((request[4], body))
}

fn make_request(kind: u8, body: &[u8]) -> Vec<u8> {
    let mut request = ((body.len() + 5) as u32).to_be_bytes().to_vec();
    request.push(kind);
    request.extend((body.len() as u32).to_be_bytes());
    request.extend(body);
    request.resize(request.len().next_multiple_of(128), 0);
    request
}

/// Fills the gaps in this phone's `own` answer with what a server found.
pub fn merge(request: &[u8], own: &[u8], server: &[u8]) -> Vec<u8> {
    let lists = |reply: &[u8]| -> Option<Vec<Vec<u8>>> {
        let number = |at: usize| Some(u32::from_be_bytes(reply.get(at..at + 4)?.try_into().ok()?) as usize);
        let (mut at, mut lists) = (8, Vec::new());
        for _ in 0..number(4)? {
            let start = at;
            let found = number(at)?;
            at += 4;
            for _ in 0..found {
                at += 4 + number(at)?;
            }
            lists.push(reply.get(start..at)?.to_vec());
        }
        Some(lists)
    };
    if request.get(4) == Some(&FETCH_BATCH) {
        if let (Some(own), Some(server)) = (lists(own), lists(server)) {
            if own.len() == server.len() {
                let mut all = (own.len() as u32).to_be_bytes().to_vec();
                own.into_iter().zip(server).for_each(|(own, server)| all.extend(if own == [0; 4] { server } else { own }));
                let mut reply = (all.len() as u32).to_be_bytes().to_vec();
                reply.extend(all);
                reply.resize(reply.len().next_multiple_of(128), 0);
                return reply;
            }
        }
    }
    server.to_vec()
}

/// "Yes", which is an empty answer.
fn done() -> Vec<u8> {
    vec![0; 128]
}

/// Whether nothing that was asked for is missing.
fn is_complete(kind: u8, reply: &[u8]) -> bool {
    let number = |at: usize| reply.get(at..at + 4).map_or(0, |bytes| u32::from_be_bytes(bytes.try_into().unwrap()) as usize);
    match kind {
        FETCH => number(4) != 0,
        FETCH_BATCH => {
            let mut at = 8;
            for _ in 0..number(4) {
                let found = number(at);
                if found == 0 {
                    return false;
                }
                at += 4;
                for _ in 0..found {
                    at += 4 + number(at);
                }
            }
            true
        }
        HEAD => reply.get(4) == Some(&1),
        _ => true,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_server_only_fills_the_gaps() {
        let batch = |lists: &[&[&[u8]]]| {
            let mut all = (lists.len() as u32).to_be_bytes().to_vec();
            for list in lists {
                all.extend((list.len() as u32).to_be_bytes());
                for record in *list {
                    all.extend((record.len() as u32).to_be_bytes());
                    all.extend(*record);
                }
            }
            let mut reply = (all.len() as u32).to_be_bytes().to_vec();
            reply.extend(all);
            reply.resize(reply.len().next_multiple_of(128), 0);
            reply
        };
        let request = [0, 0, 0, 5, FETCH_BATCH, 0, 0, 0, 0];
        let own = batch(&[&[b"mine"], &[], &[b"a", b"b"], &[]]);
        assert!(!is_complete(FETCH_BATCH, &own));
        assert!(is_complete(FETCH_BATCH, &batch(&[&[b"mine"], &[b"a"]])));
        let server = batch(&[&[], &[b"theirs"], &[], &[]]);
        assert_eq!(merge(&request, &own, &server), batch(&[&[b"mine"], &[b"theirs"], &[b"a", b"b"], &[]]));
        // Rubbish from a server is passed on as it is. The endpoint checks it.
        assert_eq!(merge(&request, &own, b"rubbish"), b"rubbish");
        assert_eq!(merge(&[0, 0, 0, 5, FETCH, 0, 0, 0, 0], &own, &server), server);
    }

    #[test]
    fn requests_are_written_as_the_sdk_does() {
        for length in [0, 1, 118, 119, 120, 5_000] {
            let body = vec![7; length];
            let request = make_request(PUT, &body);
            assert_eq!(request.len() % 128, 0);
            assert_eq!(open_request(&request), Some((PUT, &body[..])));
        }
        assert_eq!(open_request(&[0; 128]), None);
        assert_eq!(open_request(&[]), None);
    }

    fn count(delivery: &Delivery, table: &str) -> u64 {
        delivery.inner().db.query_row(&format!("SELECT count(*) FROM {table}"), [], |row| row.get(0)).unwrap()
    }

    #[test]
    fn rubbish_from_the_other_phone_does_not_pile_up() {
        let folder = tempfile::tempdir().unwrap();
        let delivery = Delivery::open(folder.path(), &HashMap::new()).unwrap();
        let chat = Chat {
            group: "01".repeat(32), config: String::new(), secret: "02".repeat(32), owner: true, nodes: vec![], copies: 2, letters: false, one_way: false,
        };
        let take_in = |part: Part| delivery.inner().take_in(&chat, Packet { got: vec![], parts: vec![part] }, 1_000).unwrap();
        for n in 0..50u8 {
            // One with the wrong name, and one with the right name that is no record.
            take_in(Part { item: [n; 16], index: 0, total: 1, kind: PUT, bytes: vec![n] });
            take_in(Part { item: item_id(9, &[n]), index: 0, total: 1, kind: 9, bytes: vec![n] });
        }
        assert_eq!(count(&delivery, "got"), 0);
        for n in 0..40u8 {
            take_in(Part { item: [n; 16], index: 0, total: 2, kind: PUT, bytes: vec![n; 1024 * 1024] });
        }
        // At most 31 have room. When one more comes, a quarter goes.
        let kept = count(&delivery, "pieces");
        assert!((23..=31).contains(&kept), "{kept}");
        let left: Vec<u8> = delivery.inner().db.query_row("SELECT item FROM pieces ORDER BY rowid DESC LIMIT 1", [], |row| row.get(0)).unwrap();
        assert_eq!(left, [39; 16], "the newest stays");

        // Tiny pieces neither fill the store nor make each one slower than the one before.
        let part = |item: u32, index: u16, total: u16| {
            Part { item: item_id(9, &item.to_be_bytes()), index, total, kind: PUT, bytes: vec![0] }
        };
        take_in(part(0, 0, MOST_PARTS + 1));
        assert_eq!(count(&delivery, "pieces"), kept);
        for item in 0..9 {
            (0..MOST_PARTS - 1).for_each(|index| take_in(part(item, index, MOST_PARTS)));
        }
        assert!(count(&delivery, "pieces") <= MOST_PIECES / 4096);
        // Many in one packet, which also comes again, and a whole record between them.
        delivery.inner().db.execute("DELETE FROM pieces", []).unwrap();
        let many = || (100..112).flat_map(|item| (0..900).map(move |index| part(item, index, MOST_PARTS))).collect::<Vec<_>>();
        for _ in 0..3 {
            delivery.inner().take_in(&chat, Packet { got: vec![], parts: many() }, 1_000).unwrap();
            let bytes: u64 = delivery.inner().db.query_row("SELECT sum(length(body) + 4096) FROM pieces", [], |row| row.get(0)).unwrap();
            assert!((MOST_PIECES / 2..=MOST_PIECES).contains(&bytes), "{bytes}");
        }
    }

    #[test]
    fn secrets_from_the_first_test_versions_are_taken_out_of_the_file() {
        let folder = tempfile::tempdir().unwrap();
        let (group, secret) = ("01".repeat(32), "02".repeat(32));
        let chat = Chat { group: group.clone(), config: String::new(), secret: secret.clone(), owner: true, nodes: vec![], copies: 2, letters: false, one_way: false };
        let delivery = Delivery::open(folder.path(), &HashMap::new()).unwrap();
        let old = serde_json::to_string(&chat).unwrap();
        delivery.inner().db.execute("INSERT INTO chats(grp, body) VALUES(?1, ?2)", params![[1u8; 32], old]).unwrap();
        drop(delivery);
        let delivery = Delivery::open(folder.path(), &[(group, secret)].into()).unwrap();
        assert_eq!(delivery.chats().unwrap(), [chat]);
        let held: String = delivery.inner().db.query_row("SELECT body FROM chats", [], |row| row.get(0)).unwrap();
        assert!(held.contains(r#""secret":"""#));
    }
}
