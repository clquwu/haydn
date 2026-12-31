use crate::packet::{pack, ItemId};
use crate::store::{Chat, Delivery, Item, Line, NodeName, DAY, MINUTE, PUT, PUT_AND_ALERT, SEND_AGAIN};
use crate::{Error, Result};
use coppice::Id;
use haydn_quil_client::identity::FalconPeerIdentity;
use haydn_quil_client::node::{Node, NodeError};
use haydn_quil_client::proto::InboxMessage;
use serde::Serialize;
use std::collections::{BTreeMap, BTreeSet};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// A node that didn't answer isn't asked again for this long.
const PAUSE: Duration = Duration::from_secs(60);
/// The other phone usually hears that its messages arrived together with an answer. Without one, after this long.
const CONFIRM_AFTER: u64 = DAY / 2;
const CONFIRM_FROM: usize = 100;
const NETWORK_CHANGED: &str = "the phone's network changed";
/// Read again each time: the other person may have two phones, and the clock of one can be behind.
const OVERLAP: u64 = 5 * 60 * 1000;
/// Or far behind. So the whole last day is read again too, but only this often.
const DAY_AGAIN: Duration = Duration::from_secs(60 * 60);
/// In that look, how far behind a clock can be. Each older day takes a connection of its own.
const HOURS_BEHIND: u64 = 6 * 60 * MINUTE;
/// And every few days everything that a node still has, for a clock that is days behind. Only for one chat in each round,
/// because that takes many connections.
const EVERYTHING: u64 = 7 * DAY;
/// Nodes that a chat left are only read this often. Many of them will be gone.
const LEFT_AGAIN: Duration = Duration::from_secs(10 * 60);
/// Around midnight, two days are read each time. That far apart, the clocks of two phones make no difference.
const AROUND_MIDNIGHT: u64 = 2 * 60 * MINUTE;
/// More than this are not kept open. The one that was not used for longest is closed.
const MOST_OPEN: usize = 32;
/// Requests to one node at the same time.
const AT_ONCE: usize = 16;

/// What one round did.
#[derive(Debug, Default, PartialEq, Eq, Serialize)]
pub struct Synced {
    /// Chats with records that their endpoint may not have read, see [`Delivery::was_read`].
    pub news: BTreeMap<String, u64>,
    /// Chats with something that this round found and that is worth waking somebody for, see [`Delivery::alert`].
    pub alerts: BTreeSet<String>,
    /// Chats that no node could be read for.
    pub unread: BTreeSet<String>,
    /// For each letterbox that goes one way, how many of its nodes were read. A single one could hide what lies there.
    pub read_from: BTreeMap<String, usize>,
    /// Chats with something for [`Delivery::send`].
    pub to_send: BTreeSet<String>,
    /// Chats with messages that the other phone didn't confirm yet.
    pub unconfirmed: BTreeSet<String>,
    /// Chats with something that no node took, see [`Delivery::for_server`].
    pub refused: BTreeSet<String>,
    /// Chats with something that fewer nodes have than wanted. The next round tries again.
    pub thin: BTreeSet<String>,
    /// Nodes that didn't answer.
    pub away: BTreeSet<String>,
}

#[derive(Default)]
struct Found {
    answered: bool,
}

struct Work {
    chat: Chat,
    group: Id,
}

impl Work {
    fn line(&self, node: &NodeName, day: u64) -> Line {
        Line { node: node.clone(), group: self.group, day }
    }
}

impl Delivery {
    /// Reads for these chats, or for all. Sends nothing, because a device may have been removed since it was written.
    pub async fn receive(self: &Arc<Self>, only: Option<&[String]>) -> Result<Synced> {
        self.round(only, false).await
    }

    /// For one chat that is being set up, where somebody waits: only where the other phone writes now. The next
    /// [`Self::receive`] still looks everywhere.
    pub async fn receive_new(self: &Arc<Self>, group: &str) -> Result<Synced> {
        self.round(Some(&[group.to_string()]), true).await
    }

    /// Opens the connections that a chat needs next, so that nobody waits for them later.
    pub async fn prepare(self: &Arc<Self>, group: &str) -> Result<()> {
        for work in self.work(Some(&[group.to_string()]), false)? {
            let lines = work.chat.nodes.iter().map(|node| work.line(node, self.now() / DAY));
            let connecting: Vec<_> = lines.map(|line| { let this = self.clone(); async move { this.ask(&line, |_| async { Ok(()) }).await } }).collect();
            let mut running = tokio::task::JoinSet::new();
            connecting.into_iter().for_each(|one| _ = running.spawn(one));
            while running.join_next().await.is_some() {}
        }
        Ok(())
    }

    async fn round(self: &Arc<Self>, only: Option<&[String]>, new: bool) -> Result<Synced> {
        let work = self.work(only, true)?;
        let mut synced = Synced::default();
        {
            let _alone = self.reading.lock().await;
            self.read(&work, new, &mut synced).await?;
        }
        for work in &work {
            if self.inner().alerted.remove(&work.group) {
                synced.alerts.insert(work.chat.group.clone());
            }
            if let Some(count) = self.inner().news(work.group)? {
                synced.news.insert(work.chat.group.clone(), count);
            }
            if self.has_to_send(work)? {
                synced.to_send.insert(work.chat.group.clone());
            }
            if self.inner().outgoing(work.group)?.iter().any(|item| item.kind == PUT) {
                synced.unconfirmed.insert(work.chat.group.clone());
            }
        }
        Ok(self.with_away(synced))
    }

    /// Sends for one chat. The caller has checked who can read it.
    pub async fn send(self: &Arc<Self>, group: &str) -> Result<Synced> {
        self.bring(group, false).await
    }

    /// The same, but ends once each record is on one node. The next [`Self::send`] brings the other copies.
    pub async fn send_first(self: &Arc<Self>, group: &str) -> Result<Synced> {
        self.bring(group, true).await
    }

    async fn bring(self: &Arc<Self>, group: &str, one_is_enough: bool) -> Result<Synced> {
        let mut synced = Synced::default();
        self.write(&self.work(Some(&[group.to_string()]), false)?, one_is_enough, &mut synced).await?;
        Ok(self.with_away(synced))
    }

    fn work(&self, only: Option<&[String]>, reading: bool) -> Result<Vec<Arc<Work>>> {
        let mut work = Vec::new();
        for chat in self.chats()? {
            // Nobody else writes into a letterbox that goes one way.
            let read = !chat.one_way || !chat.owner || !reading;
            if read && !chat.secret.is_empty() && only.is_none_or(|only| only.contains(&chat.group)) {
                work.push(Arc::new(Work { group: chat.id()?, chat }));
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

    async fn read(self: &Arc<Self>, work: &[Arc<Work>], new: bool, synced: &mut Synced) -> Result<()> {
        let room = Arc::new(tokio::sync::Semaphore::new(AT_ONCE));
        let mut running = tokio::task::JoinSet::new();
        let mut looks = Vec::new();
        for (index, work) in work.iter().enumerate() {
            let left = self.inner().left_nodes(work.group, self.now())?;
            let left = left.into_iter().filter(|node| self.is_due(work.group, node)).map(|node| (node, false)).collect::<Vec<_>>();
            for (node, current) in work.chat.nodes.iter().map(|node| (node.clone(), true)).chain(left) {
                let is_time = !new && !work.chat.one_way && self.inner().is_time_for_everything(work.group, &node.key(), self.now())?;
                looks.push((index, work, node, current, is_time));
            }
        }
        // Only for one chat in a round, the one that has waited longest for its turn.
        let everything = {
            let mut tried = self.everything_tried.lock().unwrap();
            let due = looks.iter().filter(|look| look.4).map(|look| look.1.group);
            let chat = due.min_by_key(|group| tried.get(group).copied());
            chat.inspect(|group| _ = tried.insert(*group, Instant::now()))
        };
        for (index, work, node, current, is_time) in looks {
            let place = self.inner().place(work.group, &node.key())?;
            let everything = is_time && everything == Some(work.group);
            let (this, work, room) = (self.clone(), work.clone(), room.clone());
            running.spawn(async move {
                let _turn = room.acquire_owned().await;
                let found = this.read_node(&work, &node, place, everything, new).await;
                (index, current, found)
            });
        }
        let (mut read, mut failed) = (BTreeMap::<usize, usize>::new(), BTreeSet::new());
        while let Some(done) = running.join_next().await {
            let (index, current, found) = done.map_err(|_| Error::Other("reading was cut off"))?;
            // Something that one chat's store refuses must not hold up the others.
            match found {
                Ok(found) if found.answered && current => *read.entry(index).or_default() += 1,
                Ok(_) => (),
                Err(_) => _ = failed.insert(index),
            }
        }
        for (index, work) in work.iter().enumerate() {
            let nodes = read.get(&index).copied().unwrap_or(0);
            if nodes == 0 || failed.contains(&index) {
                synced.unread.insert(work.chat.group.clone());
            } else if work.chat.one_way {
                synced.read_from.insert(work.chat.group.clone(), nodes);
            }
        }
        Ok(())
    }

    /// Whether it is time to read a node that this chat left.
    fn is_due(&self, group: Id, node: &NodeName) -> bool {
        let mut again = self.left_again.lock().unwrap();
        let now = Instant::now();
        again.retain(|_, at| *at > now);
        match again.entry((group, node.clone())) {
            std::collections::hash_map::Entry::Occupied(_) => false,
            std::collections::hash_map::Entry::Vacant(free) => {
                free.insert(now + LEFT_AGAIN);
                true
            }
        }
    }

    /// Takes in what a node has for a chat since `place`, one page after the other.
    async fn read_node(&self, work: &Work, node: &NodeName, place: u64, everything: bool, new: bool) -> Result<Found> {
        let spot = (work.group, node.clone());
        let began = self.now();
        let before = self.day_again.lock().unwrap().get(&spot).copied();
        let whole_day = !new && before.is_none_or(|(at, _)| at <= Instant::now());
        let again = if everything { EVERYTHING } else if whole_day { DAY } else { OVERLAP };
        let from = place.min(began).saturating_sub(again);
        // Each day has its own inbox. The phone may have slept over midnight since the last look.
        let since = if everything { from } else { before.map_or(from, |(_, at)| at) };
        let behind = if whole_day { HOURS_BEHIND } else { AROUND_MIDNIGHT };
        // Whoever writes there may be off since then, so each look goes back to the one before, also after a restart.
        let since = match (work.chat.one_way, before) {
            (_, None) if new => began,
            (true, None) => self.inner().last_look(work.group, &node.key())?.unwrap_or(0).min(began.saturating_sub(SEND_AGAIN)),
            _ => since,
        };
        let first = since.min(began.saturating_sub(behind)).max(began.saturating_sub(EVERYTHING + DAY)) / DAY;
        // Also days that are still to come, because it can be this phone's clock that is wrong.
        let last = (began + if everything { EVERYTHING } else { AROUND_MIDNIGHT }) / DAY;
        let found = Mutex::new((Found::default(), place.min(self.now()), None));
        let take_in = |lane: &crate::packet::Lane, page: Vec<InboxMessage>| {
            let mut found = found.lock().unwrap();
            for message in page {
                // Anybody can put something into an inbox that they know. Only the other phone moves the place.
                let Some(packet) = lane.open(&message.message) else { continue };
                if let Err(why) = self.inner().take_in(&work.chat, packet, self.now()) {
                    found.2.get_or_insert(why);
                    return false;
                }
                // Only the node says when it was, and a wrong time must not hide what comes later.
                found.1 = found.1.max(message.timestamp.min(self.now()) + 1);
            }
            true
        };
        let take_in = &take_in;
        let connect = |day: Option<u64>| async move {
            if let Some(day) = day {
                // A failure comes back when that day is read.
                let _ = self.ask(&work.line(node, day), |_| async { Ok(()) }).await;
            }
        };
        let read = |day: u64| async move {
            let lane = work.chat.lane(false, day)?;
            let line = work.line(node, day);
            let answer = self.ask(&line, |open| { let lane = lane.clone(); async move { open.read_pages(&lane.inbox, from, |page| take_in(&lane, page)).await } }).await;
            // The day that just ended or is about to begin is read each time, so that one is worth keeping it open.
            if !(began.saturating_sub(AROUND_MIDNIGHT) / DAY..=(began + AROUND_MIDNIGHT) / DAY).contains(&day) {
                self.connections.lock().unwrap().remove(&line);
            }
            Ok::<_, Error>(answer)
        };
        let mut answer = Ok(());
        // In their order, so that messages arrive in theirs. Only connecting, which takes longest, happens at the same time.
        let days: Vec<u64> = (first..=last).collect();
        'days: for days in days.chunks(4) {
            let day = |n: usize| days.get(n).copied();
            tokio::join!(connect(day(0)), connect(day(1)), connect(day(2)), connect(day(3)));
            for day in days {
                answer = read(*day).await?;
                if answer.is_err() || found.lock().unwrap().2.is_some() {
                    break 'days;
                }
            }
        }
        let (mut found, next, problem) = found.into_inner().unwrap();
        if let Some(why) = problem {
            return Err(why);
        }
        found.answered = answer.is_ok();
        if found.answered && !new {
            let again = before.filter(|_| !whole_day).map_or_else(|| Instant::now() + DAY_AGAIN, |(at, _)| at);
            self.day_again.lock().unwrap().insert(spot, (again, began));
        }
        if found.answered && (everything || work.chat.one_way) {
            self.inner().read_everything(work.group, &node.key(), began)?;
        }
        // Otherwise it is all read again, which does no harm.
        if found.answered && next != place {
            self.inner().set_place(work.group, &node.key(), next)?;
        }
        Ok(found)
    }

    async fn write(self: &Arc<Self>, work: &[Arc<Work>], one_is_enough: bool, synced: &mut Synced) -> Result<()> {
        let _alone = self.sending.lock().await;
        let mut running = tokio::task::JoinSet::new();
        for work in work {
            self.inner().send_old_again(work.group, self.now())?;
            let (this, work) = (self.clone(), work.clone());
            running.spawn(async move { this.write_chat(&work, one_is_enough).await.map(|left| (work, left)) });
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

    fn has_to_send(&self, work: &Work) -> Result<bool> {
        let now = self.now();
        let mut inner = self.inner();
        inner.send_old_again(work.group, now)?;
        if inner.outgoing(work.group)?.iter().any(|item| {
            // Another copy can wait until a node for it is back.
            item.nodes.is_empty()
                || item.nodes.len() < work.chat.copies
                    && work.chat.nodes.iter().any(|node| !item.nodes.contains_key(&node.key()) && !self.is_away(node))
        }) {
            return Ok(true);
        }
        let (to_confirm, since) = inner.to_confirm(work.group)?;
        Ok(is_time_to_confirm(&to_confirm, since, now))
    }

    /// Returns everything that isn't confirmed yet.
    async fn write_chat(&self, work: &Work, one_is_enough: bool) -> Result<Vec<Item>> {
        let (mut to_confirm, since) = self.inner().to_confirm(work.group)?;
        let now = self.now();
        let mut confirm = is_time_to_confirm(&to_confirm, since, now);
        for node in &work.chat.nodes {
            if one_is_enough && self.inner().outgoing(work.group)?.iter().all(|item| !item.nodes.is_empty()) {
                break;
            }
            let missing: Vec<(ItemId, u8, Vec<u8>)> = {
                let inner = self.inner();
                let wanted = |item: &Item| item.nodes.len() < work.chat.copies && !item.nodes.contains_key(&node.key());
                let items = inner.outgoing(work.group)?.into_iter().filter(wanted);
                items.map(|item| Ok((item.id, if item.alerts { PUT_AND_ALERT } else { item.kind }, inner.body(work.group, &item)?))).collect::<Result<_>>()?
            };
            if missing.is_empty() && !confirm {
                continue;
            }
            for (packet, complete) in pack(&to_confirm, &missing) {
                let (timestamp, before) = self.inner().next_time(work.group, self.now())?;
                let day = timestamp / DAY;
                let lane = work.chat.lane(true, day)?;
                let message = InboxMessage {
                    address: lane.inbox.to_vec(),
                    timestamp,
                    message: lane.seal(&packet),
                    ..Default::default()
                };
                if !self.is_away(node) && !self.inner().may_send(&node.key(), work.chat.letters, message.message.len(), self.now())? {
                    break;
                }
                match self.ask(&work.line(node, day), |open| { let message = message.clone(); async move { open.put(message).await } }).await {
                    Ok(()) => (),
                    Err(NodeError::Away(_)) => break,
                    Err(_) => {
                        // Nobody has seen this time. It may be far ahead, from before the phone's clock was corrected.
                        self.inner().take_time_back(work.group, timestamp, before)?;
                        break;
                    }
                }
                self.inner().stored(work.group, &node.key(), &complete, &packet.got, self.now())?;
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
        line: &Line,
        what: impl Fn(Arc<Node>) -> F + Clone,
    ) -> std::result::Result<T, NodeError>
    where
        F: Send,
    {
        let node = &line.node;
        let mut network = self.network.subscribe();
        if self.is_away(node) {
            return Err(NodeError::Away("it didn't answer a moment ago".to_string()));
        }
        let known = self.open_connection(line);
        if let Some(known) = known {
            let answer = tokio::select! {
                biased;
                _ = network.changed() => Err(NodeError::Away(NETWORK_CHANGED.to_string())),
                answer = what(known.clone()) => answer,
            };
            match answer {
                Err(NodeError::Away(_)) => self.forget_connection(line, &known),
                answer => return answer,
            };
        }
        network.borrow_and_update();
        // The network first in each of these, so that nothing goes out without a proxy that was just set.
        let open = tokio::select! {
            biased;
            // Says nothing about the node.
            _ = network.changed() => return Err(NodeError::Away(NETWORK_CHANGED.to_string())),
            open = self.connect(line) => open?,
        };
        let answer = tokio::select! {
            biased;
            _ = network.changed() => {
                self.forget_connection(line, &open);
                return Err(NodeError::Away(NETWORK_CHANGED.to_string()));
            }
            answer = what(open.clone()) => answer,
        };
        // Unless somebody has a newer connection by now.
        if matches!(answer, Err(NodeError::Away(_))) && self.forget_connection(line, &open) {
            self.pause(node);
        }
        answer
    }

    fn open_connection(&self, line: &Line) -> Option<Arc<Node>> {
        let mut connections = self.connections.lock().unwrap();
        let (open, used) = connections.get_mut(line)?;
        *used = Instant::now();
        Some(open.clone())
    }

    /// Whoever needs the same one at the same time shares it.
    async fn connect(&self, line: &Line) -> std::result::Result<Arc<Node>, NodeError> {
        let node = &line.node;
        let turn = {
            let mut connecting = self.connecting.lock().unwrap();
            connecting.retain(|_, turn| Arc::strong_count(turn) > 1);
            connecting.entry(line.clone()).or_default().clone()
        };
        let _turn = turn.lock().await;
        if let Some(open) = self.open_connection(line) {
            return Ok(open);
        }
        if self.is_away(node) {
            return Err(NodeError::Away("it didn't answer a moment ago".to_string()));
        }
        let as_whom = FalconPeerIdentity::generate();
        let proxy = self.proxy.lock().unwrap().clone();
        let mut opening = std::pin::pin!(Node::connect_through(proxy.as_deref(), &node.address, node.id.as_deref(), &as_whom));
        // Each step holds the proxy, so none can still begin once [`Self::set_proxy`] has returned.
        let opened = std::future::poll_fn(|cx| {
            let now = self.proxy.lock().unwrap();
            if *now != proxy {
                return std::task::Poll::Ready(None);
            }
            std::future::Future::poll(opening.as_mut(), cx).map(Some)
        });
        // Says nothing about the node.
        let Some(opened) = opened.await else { return Err(NodeError::Away(NETWORK_CHANGED.to_string())) };
        match opened {
            Ok(open) => {
                let open = Arc::new(open);
                let mut connections = self.connections.lock().unwrap();
                // [`Self::set_proxy`] changes the proxy first and then clears these, so one of the two always notices.
                if *self.proxy.lock().unwrap() != proxy {
                    return Err(NodeError::Away(NETWORK_CHANGED.to_string()));
                }
                while connections.len() >= MOST_OPEN {
                    let oldest = connections.iter().min_by_key(|(_, (_, used))| *used).map(|(line, _)| line.clone());
                    oldest.and_then(|line| connections.remove(&line));
                }
                connections.insert(line.clone(), (open.clone(), Instant::now()));
                Ok(open)
            }
            Err(why) => {
                if let NodeError::Away(_) = why {
                    self.pause(node);
                }
                Err(why)
            }
        }
    }

    fn is_away(&self, node: &NodeName) -> bool {
        self.away_until.lock().unwrap().get(node).is_some_and(|until| *until > Instant::now())
    }

    fn pause(&self, node: &NodeName) {
        self.away_until.lock().unwrap().insert(node.clone(), Instant::now() + PAUSE);
    }

    /// Only this one, and whether it was still in use.
    fn forget_connection(&self, line: &Line, ended: &Arc<Node>) -> bool {
        let mut connections = self.connections.lock().unwrap();
        let same = connections.get(line).is_some_and(|(open, _)| Arc::ptr_eq(open, ended));
        if same {
            connections.remove(line);
        }
        same
    }

    /// `host:port` of a SOCKS5 proxy that everything goes through from now on.
    pub fn set_proxy(&self, proxy: Option<String>) {
        {
            let mut now = self.proxy.lock().unwrap();
            if *now == proxy {
                return;
            }
            *now = proxy;
        }
        self.network_changed();
    }

    /// The phone lost its network or has another one, so every connection is dead and every node may answer again.
    pub fn network_changed(&self) {
        self.connections.lock().unwrap().clear();
        self.away_until.lock().unwrap().clear();
        self.network.send_modify(|count| *count += 1);
    }
}

fn is_time_to_confirm(items: &[ItemId], since: Option<u64>, now: u64) -> bool {
    items.len() >= CONFIRM_FROM || since.is_some_and(|since| since + CONFIRM_AFTER <= now)
}
