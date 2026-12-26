use crate::packet::{pack, ItemId, Lane};
use crate::store::{Chat, Delivery, Item, NodeName, DAY};
use crate::{Error, Result};
use coppice::Id;
use haydn_quil_client::node::{Node, NodeError};
use haydn_quil_client::proto::InboxMessage;
use serde::Serialize;
use std::collections::BTreeSet;
use std::sync::Arc;
use std::time::{Duration, Instant};

/// A node that didn't answer isn't asked again for this long.
const PAUSE: Duration = Duration::from_secs(60);
/// The other phone usually hears that its messages arrived together with an answer. Without one, after this long.
const CONFIRM_AFTER: u64 = DAY / 2;
const CONFIRM_FROM: usize = 100;
const NETWORK_CHANGED: &str = "the phone's network changed";
/// Read again each time: the other person may have two phones, and the clock of one can be behind.
const OVERLAP: u64 = 5 * 60 * 1000;
/// Requests to one node at the same time.
const AT_ONCE: usize = 16;

/// What one round did.
#[derive(Debug, Default, PartialEq, Eq, Serialize)]
pub struct Synced {
    /// Chats with new records from the other phone.
    pub news: BTreeSet<String>,
    /// Chats that no node could be read for.
    pub unread: BTreeSet<String>,
    /// Chats with something that no node took, see [`Delivery::for_server`].
    pub refused: BTreeSet<String>,
    /// Chats with something that fewer nodes have than wanted. The next round tries again.
    pub thin: BTreeSet<String>,
    /// Nodes that didn't answer.
    pub away: BTreeSet<String>,
}

struct Work {
    chat: Chat,
    group: Id,
    mine: Lane,
    theirs: Lane,
}

impl Delivery {
    /// Reads and sends for these chats, or for all.
    pub async fn sync(self: &Arc<Self>, only: Option<&[String]>) -> Result<Synced> {
        let work = self.work(only)?;
        let mut synced = Synced::default();
        {
            let _alone = self.reading.lock().await;
            self.read(&work, &mut synced).await?;
        }
        self.write(&work, &mut synced).await?;
        Ok(self.with_away(synced))
    }

    /// Only sends, for one chat.
    pub async fn send(self: &Arc<Self>, group: &str) -> Result<Synced> {
        let mut synced = Synced::default();
        self.write(&self.work(Some(&[group.to_string()]))?, &mut synced).await?;
        Ok(self.with_away(synced))
    }

    fn work(&self, only: Option<&[String]>) -> Result<Vec<Arc<Work>>> {
        let mut work = Vec::new();
        for chat in self.chats()? {
            if !chat.secret.is_empty() && only.is_none_or(|only| only.contains(&chat.group)) {
                let (mine, theirs) = chat.lanes()?;
                work.push(Arc::new(Work { group: chat.id()?, mine, theirs, chat }));
            }
        }
        Ok(work)
    }

    fn with_away(&self, mut synced: Synced) -> Synced {
        for node in self.away_until.lock().unwrap().iter().filter(|(_, until)| **until > Instant::now()) {
            synced.away.insert(node.0.address.clone());
        }
        synced
    }

    pub fn clean_up(&self) -> Result<()> {
        self.inner().clean_up(self.now())
    }

    async fn read(self: &Arc<Self>, work: &[Arc<Work>], synced: &mut Synced) -> Result<()> {
        let room = Arc::new(tokio::sync::Semaphore::new(AT_ONCE));
        let mut running = tokio::task::JoinSet::new();
        for (index, work) in work.iter().enumerate() {
            for node in work.chat.nodes.clone() {
                let place = self.inner().place(work.group, &node.address, &work.theirs.inbox)?;
                let from = place.min(self.now()).saturating_sub(OVERLAP);
                let (this, inbox, room) = (self.clone(), work.theirs.inbox, room.clone());
                running.spawn(async move {
                    let _turn = room.acquire_owned().await;
                    let found = this.ask(&node, |open| async move { open.read(&inbox, from).await }).await;
                    (index, node, place, found)
                });
            }
        }
        let mut read = BTreeSet::new();
        while let Some(done) = running.join_next().await {
            let (index, node, place, found) = done.map_err(|_| Error::Other("reading was cut off"))?;
            let Ok(found) = found else { continue };
            let work = &work[index];
            read.insert(index);
            let mut next = place.min(self.now());
            for message in found {
                // Anybody can put something into an inbox that they know. Only the other phone moves the place.
                let Some(packet) = work.theirs.open(&message.message) else { continue };
                if self.inner().take_in(work.group, packet, self.now())? {
                    synced.news.insert(work.chat.group.clone());
                }
                // Only the node says when it was, and a wrong time must not hide what comes later.
                next = next.max(message.timestamp.min(self.now()) + 1);
            }
            if next != place {
                self.inner().set_place(work.group, &node.address, &work.theirs.inbox, next)?;
            }
        }
        for (index, work) in work.iter().enumerate() {
            if !read.contains(&index) {
                synced.unread.insert(work.chat.group.clone());
            }
        }
        Ok(())
    }

    async fn write(self: &Arc<Self>, work: &[Arc<Work>], synced: &mut Synced) -> Result<()> {
        let _alone = self.sending.lock().await;
        let mut running = tokio::task::JoinSet::new();
        for work in work {
            self.inner().send_old_again(work.group, self.now())?;
            let (this, work) = (self.clone(), work.clone());
            running.spawn(async move { this.write_chat(&work).await.map(|left| (work, left)) });
        }
        while let Some(done) = running.join_next().await {
            let (work, left) = done.map_err(|_| Error::Other("sending was cut off"))??;
            if left.iter().any(|item| item.nodes.is_empty()) {
                synced.refused.insert(work.chat.group.clone());
            }
            if left.iter().any(|item| item.nodes.len() < work.chat.copies) {
                synced.thin.insert(work.chat.group.clone());
            }
        }
        Ok(())
    }

    /// Returns everything that isn't confirmed yet.
    async fn write_chat(&self, work: &Work) -> Result<Vec<Item>> {
        let (mut to_confirm, since) = self.inner().to_confirm(work.group)?;
        let now = self.now();
        let mut confirm = to_confirm.len() >= CONFIRM_FROM || since.is_some_and(|since| since + CONFIRM_AFTER <= now);
        for node in &work.chat.nodes {
            let missing: Vec<(ItemId, u8, Vec<u8>)> = {
                let items = self.inner().outgoing(work.group)?;
                let wanted = |item: &Item| item.nodes.len() < work.chat.copies && !item.nodes.contains_key(&node.address);
                items.into_iter().filter(wanted).map(|item| (item.id, item.kind, item.body)).collect()
            };
            if missing.is_empty() && !confirm {
                continue;
            }
            for (packet, complete) in pack(&to_confirm, &missing) {
                let timestamp = self.inner().next_time(work.group, self.now())?;
                let message = InboxMessage {
                    address: work.mine.inbox.to_vec(),
                    timestamp,
                    message: work.mine.seal(&packet),
                    ..Default::default()
                };
                if self.ask(node, |open| { let message = message.clone(); async move { open.put(message).await } }).await.is_err() {
                    break;
                }
                self.inner().stored(work.group, &node.address, &complete, &packet.got, self.now())?;
                if !packet.got.is_empty() {
                    // Told once, not on every node. Should it get lost, the other phone sends its messages again.
                    to_confirm.clear();
                    confirm = false;
                }
            }
        }
        self.inner().outgoing(work.group)
    }

    /// Over the open connection, or a new one if that has ended meanwhile.
    async fn ask<T, F: std::future::Future<Output = std::result::Result<T, NodeError>>>(
        &self,
        node: &NodeName,
        what: impl Fn(Arc<Node>) -> F + Clone,
    ) -> std::result::Result<T, NodeError>
    where
        F: Send,
    {
        let mut network = self.network.subscribe();
        if self.away_until.lock().unwrap().get(node).is_some_and(|until| *until > Instant::now()) {
            return Err(NodeError::Away("it didn't answer a moment ago".to_string()));
        }
        let known = self.connections.lock().unwrap().get(node).cloned();
        if let Some(known) = known {
            let answer = tokio::select! {
                answer = what(known) => answer,
                _ = network.changed() => Err(NodeError::Away(NETWORK_CHANGED.to_string())),
            };
            match answer {
                Err(NodeError::Away(_)) => {
                    self.connections.lock().unwrap().remove(node);
                }
                answer => return answer,
            }
        }
        network.borrow_and_update();
        let proxy = self.proxy.lock().unwrap().clone();
        let anew = async {
            let open = Arc::new(Node::connect_through(proxy.as_deref(), &node.address, node.id.as_deref(), &self.identity).await?);
            self.connections.lock().unwrap().insert(node.clone(), open.clone());
            what(open).await
        };
        let answer = tokio::select! {
            answer = anew => answer,
            _ = network.changed() => {
                // Says nothing about the node.
                self.connections.lock().unwrap().remove(node);
                return Err(NodeError::Away(NETWORK_CHANGED.to_string()));
            }
        };
        if let Err(NodeError::Away(_)) = answer {
            self.connections.lock().unwrap().remove(node);
            self.away_until.lock().unwrap().insert(node.clone(), Instant::now() + PAUSE);
        }
        answer
    }

    /// `host:port` of a SOCKS5 proxy that everything goes through from now on.
    pub fn set_proxy(&self, proxy: Option<String>) {
        if *self.proxy.lock().unwrap() != proxy {
            *self.proxy.lock().unwrap() = proxy;
            self.network_changed();
        }
    }

    /// The phone lost its network or has another one, so every connection is dead and every node may answer again.
    pub fn network_changed(&self) {
        self.connections.lock().unwrap().clear();
        self.away_until.lock().unwrap().clear();
        self.network.send_modify(|count| *count += 1);
    }
}
