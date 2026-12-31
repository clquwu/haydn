//! Two phones with real encrypted chats. The first messages go over a Haydn server, the others over Quilibrium.

use coppice::*;
use haydn_quil_client::stand_in::StandIn;
use haydn_quil_delivery::{merge, Chat, Delivery, NodeName, Reply, Synced};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

const DAY: u64 = 24 * 60 * 60 * 1000;
static AHEAD: AtomicU64 = AtomicU64::new(0);

/// Tests that change it run alone, see [`clock_is_mine`]. All others hold [`clock_stays`].
fn clock() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_millis() as u64 + AHEAD.load(Ordering::SeqCst)
}

static CLOCK: tokio::sync::RwLock<()> = tokio::sync::RwLock::const_new(());

async fn clock_stays() -> tokio::sync::RwLockReadGuard<'static, ()> {
    CLOCK.read().await
}

async fn clock_is_mine() -> tokio::sync::RwLockWriteGuard<'static, ()> {
    let guard = CLOCK.write().await;
    AHEAD.store(0, Ordering::SeqCst);
    guard
}

/// What the app does between an endpoint and the network.
#[derive(Clone)]
struct Route {
    server: MemoryDelivery,
    server_is_up: Arc<Mutex<bool>>,
    asked_server: Arc<Mutex<Vec<u8>>>,
    /// Set while the endpoint looks at the server's list of messages and not at its own.
    look_at_server: Arc<Mutex<bool>>,
    quil: Arc<Mutex<Option<(String, Arc<Delivery>)>>>,
}

impl Route {
    fn ask_server(&self, request: &[u8]) -> Result<Vec<u8>> {
        if !*self.server_is_up.lock().unwrap() {
            return Err(Error::State);
        }
        self.asked_server.lock().unwrap().push(request[4]);
        self.server.clone().handle(request)
    }
}

impl DeliveryTransport for Route {
    fn server_identity(&self) -> Id {
        [5; 32]
    }

    fn exchange(&mut self, request: &[u8]) -> Result<Vec<u8>> {
        const POLL: u8 = 6;
        let quil = self.quil.lock().unwrap().clone();
        let Some((group, quil)) = quil.filter(|_| request[4] != POLL || !*self.look_at_server.lock().unwrap()) else {
            return self.ask_server(request);
        };
        match quil.exchange(&group, request).map_err(|_| Error::State)? {
            Reply::Done(reply) => Ok(reply),
            Reply::Incomplete(reply) => Ok(self.ask_server(request).map_or(reply.clone(), |more| merge(request, &reply, &more))),
            Reply::AskServer => self.ask_server(request),
        }
    }
}

type Device = Driver<MemoryStore, ReplicatedDelivery<Route>, Arc<Mutex<TrustedAuthority>>>;

struct Phone {
    device: Device,
    route: Route,
    chat: Chat,
    quil: Arc<Delivery>,
    folder: tempfile::TempDir,
    read: Vec<String>,
}

impl Phone {
    /// Reads what its own store has, and the server's list if `server`.
    fn read(&mut self, server: bool) {
        *self.route.look_at_server.lock().unwrap() = server;
        loop {
            let report = self.device.poll_delivery().unwrap();
            for event in report.events {
                if let Event::Message { plaintext, .. } = event {
                    self.read.push(String::from_utf8(plaintext.to_vec()).unwrap());
                }
            }
            if !report.mailbox_more {
                break;
            }
        }
        *self.route.look_at_server.lock().unwrap() = false;
    }

    fn send(&mut self, text: &str) {
        self.device.send(text.as_bytes()).unwrap();
    }

    async fn sync(&mut self) -> Synced {
        let received = self.quil.receive(None).await.unwrap();
        self.read(false);
        received.news.iter().for_each(|(group, count)| self.quil.was_read(group, *count).unwrap());
        if !received.to_send.contains(&self.chat.group) {
            return received;
        }
        let sent = self.quil.send(&self.chat.group).await.unwrap();
        Synced { refused: sent.refused, thin: sent.thin, away: sent.away, ..received }
    }

    /// From now on, without the server.
    fn move_to_nodes(&mut self) {
        self.quil.set_chat(&self.chat).unwrap();
        *self.route.quil.lock().unwrap() = Some((self.chat.group.clone(), self.quil.clone()));
        *self.route.server_is_up.lock().unwrap() = false;
    }

    /// The app was closed and opened again.
    fn restart(&mut self) {
        *self.route.quil.lock().unwrap() = None;
        // Only one at a time may have the files open.
        let elsewhere = tempfile::tempdir().unwrap();
        self.quil = Arc::new(Delivery::open(elsewhere.path(), &Default::default()).unwrap());
        let secrets = [(self.chat.group.clone(), self.chat.secret.clone())].into();
        self.quil = Arc::new(Delivery::open_with_clock(self.folder.path(), &secrets, clock).unwrap());
        *self.route.quil.lock().unwrap() = Some((self.chat.group.clone(), self.quil.clone()));
    }
}

/// Two people whose chat was set up over a server that is down from now on.
fn two_phones(nodes: Vec<NodeName>, copies: usize) -> [Phone; 2] {
    let (mut phones, ids) = two_strangers(nodes, copies);
    let plan = InventoryPlan::new(&ids).unwrap();
    for publisher in plan.publishers() {
        let letters = provision(&mut phones, &ids, &plan, publisher);
        accept(&mut phones, &ids, letters);
        phones.iter_mut().for_each(|phone| drop(phone.device.poll().unwrap()));
    }
    phones[0].device.change_members(&ids, Policy::None).unwrap();
    phones[1].device.sync().unwrap();
    phones[0].send("over the server");
    phones[1].read(false);
    assert_eq!(phones[1].read, ["over the server"]);

    for phone in &mut phones {
        phone.move_to_nodes();
        phone.route.asked_server.lock().unwrap().clear();
        phone.read.clear();
    }
    phones
}

/// One phone makes keys for both. What it returns is what the app brings the other one in the letters of the setup.
fn provision(phones: &mut [Phone; 2], ids: &[Id], plan: &InventoryPlan, publisher: Id) -> Vec<EnrollmentDelivery> {
    let required = plan.required_offers(publisher, ids[0]).unwrap();
    let offers: Vec<_> = phones
        .iter()
        .map(|phone| phone.device.join_request().unwrap())
        .filter(|offer| required.binary_search(&offer.device_id()).is_ok())
        .collect();
    let from = ids.iter().position(|id| *id == publisher).unwrap();
    phones[from].device.provision_inventory(plan, &offers, ids[0], 8).unwrap().0
}

fn accept(phones: &mut [Phone; 2], ids: &[Id], letters: Vec<EnrollmentDelivery>) {
    for delivery in letters {
        let to = ids.iter().position(|id| *id == delivery.recipient).unwrap();
        phones[to].device.accept_inventory(&[delivery.request]).unwrap();
    }
}

/// Two people who don't have a chat yet.
fn two_strangers(nodes: Vec<NodeName>, copies: usize) -> ([Phone; 2], Vec<Id>) {
    let authority = Arc::new(Mutex::new(TrustedAuthority::new()));
    let config = GroupConfig::new(authority.lock().unwrap().public_key(), Limits::default()).unwrap();
    let server = MemoryDelivery::default();
    server.register_group(config.delivery_config()).unwrap();
    let phones = [true, false].map(|owner| {
        let route = Route {
            server: server.clone(),
            server_is_up: Arc::new(Mutex::new(true)),
            asked_server: Default::default(),
            look_at_server: Default::default(),
            quil: Default::default(),
        };
        let client = Client::create(MemoryStore::default(), config.clone()).unwrap();
        let device =
            Driver::new(client, ReplicatedDelivery::new(route.clone()), authority.clone(), DriverOptions::default()).unwrap();
        let folder = tempfile::tempdir().unwrap();
        let quil = Arc::new(Delivery::open_with_clock(folder.path(), &Default::default(), clock).unwrap());
        let chat = Chat {
            group: hex::encode(config.group_id()),
            config: hex::encode(config.delivery_config().to_service_bytes()),
            secret: "2a".repeat(32),
            owner,
            nodes: nodes.clone(),
            copies,
            letters: false,
            one_way: false,
        };
        Phone { device, route, chat, quil, folder, read: Vec::new() }
    });
    let ids = phones.iter().map(|phone| phone.device.join_request().unwrap().device_id()).collect();
    (phones, ids)
}

fn names(nodes: &[StandIn]) -> Vec<NodeName> {
    nodes.iter().map(|node| NodeName { address: node.address.clone(), id: Some(node.id.clone()) }).collect()
}

async fn three_nodes() -> Vec<StandIn> {
    vec![StandIn::start().await, StandIn::start().await, StandIn::start().await]
}

/// A conversation in both directions, with every message arriving once and in order.
#[tokio::test(flavor = "multi_thread")]
async fn a_locked_phone_hears_what_is_worth_waking_somebody_for() {
    let _clock = clock_stays().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 2);
    let group = phones[0].chat.group.clone();
    phones[0].send("somebody read something");
    phones[0].sync().await;
    let round = phones[1].quil.receive(None).await.unwrap();
    assert!(round.news.contains_key(&group) && round.alerts.is_empty(), "{round:?}");

    phones[0].send("a message");
    phones[0].quil.alert(&group).unwrap();
    // Still known when the app was closed before a node took it.
    phones[0].restart();
    phones[0].sync().await;
    let round = phones[1].quil.receive(None).await.unwrap();
    assert!(round.alerts.contains(&group), "{round:?}");
    // Once, although there are two copies and the last minutes are read again.
    let round = phones[1].quil.receive(None).await.unwrap();
    assert!(round.news.contains_key(&group) && round.alerts.is_empty(), "{round:?}");
    phones[1].read(false);
    assert_eq!(phones[1].read, ["somebody read something", "a message"]);
    assert!(phones[1].sync().await.unread.is_empty());
}

async fn talk(phones: &mut [Phone; 2], rounds: usize) {
    for round in 0..rounds {
        for from in [0, 1] {
            let text = format!("{round} from {from}");
            phones[from].send(&text);
            phones[from].sync().await;
            phones[1 - from].sync().await;
            assert_eq!(phones[1 - from].read.pop().as_deref(), Some(&text[..]));
            assert!(phones[1 - from].read.is_empty(), "{:?}", phones[1 - from].read);
        }
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn a_chat_goes_on_over_nodes_while_the_server_is_down() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 2);
    let texts: Vec<Vec<u8>> = {
        talk(&mut phones, 5).await;
        nodes.iter().flat_map(|node| node.messages()).map(|message| message.message).collect()
    };
    for phone in &phones {
        assert!(phone.route.asked_server.lock().unwrap().is_empty());
    }
    let sizes: Vec<usize> = texts.iter().map(Vec::len).collect();
    println!("{} packets for 10 messages on 2 nodes each, sizes {sizes:?}", sizes.len());
    // Nodes see neither the text nor which chat it is.
    let group = phones[0].chat.id_bytes();
    for text in &texts {
        assert!(!text.windows(32).any(|window| window == group));
        assert!(!text.windows(6).any(|window| window == b" from "));
    }
    // Two copies of each, spread over the nodes.
    assert!(nodes[2].messages().is_empty());
}

#[tokio::test(flavor = "multi_thread")]
async fn any_one_node_can_be_down_at_any_time() {
    let _clock = clock_stays().await;
    let mut nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 2);
    phones[0].send("while all are there");
    let synced = phones[0].sync().await;
    assert!(synced.refused.is_empty() && synced.thin.is_empty(), "{synced:?}");
    // The one that both use first.
    drop(nodes.remove(0));
    let synced = phones[1].sync().await;
    assert_eq!(phones[1].read, ["while all are there"]);
    assert_eq!(synced.away.len(), 1);
    phones[1].read.clear();
    talk(&mut phones, 3).await;
    assert!(!nodes[1].messages().is_empty());
}

#[tokio::test(flavor = "multi_thread")]
async fn messages_wait_until_a_node_is_back_and_survive_a_restart() {
    let _clock = clock_stays().await;
    let mut nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 2);
    nodes.iter().for_each(|node| node.set_full(true));
    phones[0].send("first");
    phones[0].send("second");
    let synced = phones[0].sync().await;
    assert_eq!(synced.refused.len(), 1);
    phones[0].restart();
    nodes[1].set_full(false);
    let synced = phones[0].sync().await;
    assert!(synced.refused.is_empty());
    assert_eq!(synced.thin.len(), 1, "only one node has them");
    phones[1].sync().await;
    assert_eq!(phones[1].read, ["first", "second"]);

    // The other copy follows as soon as another node has room. Nothing arrives twice.
    nodes[2].set_full(false);
    assert!(phones[0].sync().await.thin.is_empty());
    phones[1].restart();
    phones[1].sync().await;
    assert_eq!(phones[1].read, ["first", "second"]);

    // Nobody there at all.
    nodes.clear();
    phones[1].send("into the void");
    let synced = phones[1].sync().await;
    assert_eq!((synced.unread.len(), synced.refused.len(), synced.away.len()), (1, 1, 3));
}

#[tokio::test(flavor = "multi_thread")]
async fn a_chat_can_move_to_other_nodes() {
    let _clock = clock_stays().await;
    let before = three_nodes().await;
    let mut phones = two_phones(names(&before), 2);
    talk(&mut phones, 1).await;
    phones[0].send("only on the old nodes");
    assert!(phones[0].sync().await.thin.is_empty());

    // One of them stays. The other two are gone for good before the message was read.
    let new = StandIn::start().await;
    let mut before = before.into_iter();
    let stays = before.nth(2).unwrap();
    drop(before);
    let nodes = vec![names(std::slice::from_ref(&new)).remove(0), names(std::slice::from_ref(&stays)).remove(0)];
    for phone in &mut phones {
        phone.chat.nodes = nodes.clone();
        phone.quil.set_chat(&phone.chat).unwrap();
    }
    assert!(phones[0].sync().await.thin.is_empty(), "both copies are on the new ones");
    phones[1].sync().await;
    assert_eq!(phones[1].read, ["only on the old nodes"]);
    phones[1].read.clear();
    talk(&mut phones, 2).await;
}

/// The other phone wrote to the old nodes and is off since, so only they have it.
#[tokio::test(flavor = "multi_thread")]
async fn what_lies_on_nodes_that_a_chat_left_is_still_read() {
    let _clock = clock_is_mine().await;
    let (old, new) = (three_nodes().await, three_nodes().await);
    let mut phones = two_phones(names(&old), 2);
    talk(&mut phones, 1).await;
    phones[0].send("before it was off");
    assert!(phones[0].sync().await.thin.is_empty());
    let phone = &mut phones[1];
    phone.chat.nodes = names(&new);
    phone.quil.set_chat(&phone.chat).unwrap();
    phone.quil.set_chat(&phone.chat).unwrap();
    phone.restart();
    let synced = phone.sync().await;
    assert_eq!((synced.news.len(), synced.unread.len()), (1, 0));
    assert_eq!(phone.read, ["before it was off"]);
    assert_eq!(phone.sync().await.news.len(), 0);
    // Old nodes don't count when the new ones don't answer.
    phone.restart();
    new.iter().for_each(|node| node.set_full(true));
    drop(new);
    assert_eq!(phone.sync().await.unread.len(), 1);
    // After more than a week, nobody asks them any more.
    phone.quil.clean_up().unwrap();
    assert_eq!(phone.read.len(), 1);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_node_that_was_set_up_anew_gets_everything_again() {
    let _clock = clock_stays().await;
    let mut nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 3);
    talk(&mut phones, 1).await;
    phones[0].send("it had this");
    assert!(phones[0].sync().await.thin.is_empty());
    for node in &mut nodes {
        node.replace().await;
    }
    for phone in &mut phones {
        phone.chat.nodes = names(&nodes);
        phone.quil.set_chat(&phone.chat).unwrap();
        phone.quil.network_changed();
    }
    assert!(phones[0].sync().await.thin.is_empty());
    assert!(nodes.iter().all(|node| !node.messages().is_empty()));
    phones[1].sync().await;
    assert_eq!(phones[1].read, ["it had this"]);
    phones[1].read.clear();
    talk(&mut phones, 1).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn nothing_waits_for_an_answer_over_a_network_that_is_gone() {
    let _clock = clock_stays().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 2);
    talk(&mut phones, 1).await;
    nodes.iter().for_each(|node| node.set_silent(true));
    phones[0].send("while the network changes");
    let (sending, group) = (phones[0].quil.clone(), phones[0].chat.group.clone());
    let sending = tokio::spawn(async move { sending.send(&group).await.unwrap() });
    tokio::time::sleep(std::time::Duration::from_millis(500)).await;
    assert!(!sending.is_finished());
    nodes.iter().for_each(|node| node.set_silent(false));
    phones[0].quil.network_changed();
    let synced = tokio::time::timeout(std::time::Duration::from_secs(4), sending).await.expect("it still waits").unwrap();
    assert!(synced.refused.is_empty() && synced.thin.is_empty() && synced.away.is_empty(), "{synced:?}");
    talk_after(&mut phones, "while the network changes").await;
}

async fn talk_after(phones: &mut [Phone; 2], waiting: &str) {
    phones[1].sync().await;
    assert_eq!(phones[1].read, [waiting]);
    phones[1].read.clear();
    talk(phones, 1).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn what_no_node_takes_goes_over_the_server() {
    let _clock = clock_stays().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 2);
    talk(&mut phones, 1).await;
    nodes.iter().for_each(|node| node.set_full(true));
    phones[0].send("no room on the nodes");
    let synced = phones[0].sync().await;
    let group = synced.refused.first().unwrap().clone();
    *phones[0].route.server_is_up.lock().unwrap() = true;
    for request in phones[0].quil.for_server(&group, false).unwrap() {
        phones[0].route.ask_server(&request).unwrap();
        phones[0].quil.handed_over(&group, &request).unwrap();
    }
    assert!(phones[0].sync().await.refused.is_empty());

    *phones[1].route.server_is_up.lock().unwrap() = true;
    phones[1].sync().await;
    assert!(phones[1].read.is_empty());
    phones[1].read(true);
    assert_eq!(phones[1].read, ["no room on the nodes"]);

    // One that is only on the server is found after a later one on the nodes.
    phones[1].read.clear();
    phones[0].send("first, on the server");
    phones[0].sync().await;
    for request in phones[0].quil.for_server(&group, false).unwrap() {
        phones[0].route.ask_server(&request).unwrap();
        phones[0].quil.handed_over(&group, &request).unwrap();
    }
    nodes.iter().for_each(|node| node.set_full(false));
    phones[0].send("second, on the nodes");
    phones[0].sync().await;
    *phones[1].route.server_is_up.lock().unwrap() = false;
    phones[1].sync().await;
    assert_eq!(phones[1].read, ["second, on the nodes"]);
    *phones[1].route.server_is_up.lock().unwrap() = true;
    phones[1].read(true);
    assert_eq!(phones[1].read, ["second, on the nodes", "first, on the server"]);

    // Back to the nodes, and the server isn't needed any more.
    phones[1].read.clear();
    nodes.iter().for_each(|node| node.set_full(false));
    phones.iter().for_each(|phone| *phone.route.server_is_up.lock().unwrap() = false);
    talk(&mut phones, 2).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn a_chat_that_stops_leaves_nothing_behind_on_nodes() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 2);
    let group = phones[0].chat.group.clone();
    talk(&mut phones, 1).await;
    phones[1].read.clear();
    phones[0].send("read from a node, not confirmed");
    phones[0].sync().await;
    phones[1].sync().await;
    phones[0].send("still on the nodes");
    let synced = phones[0].sync().await;
    assert!(synced.unconfirmed.contains(&group) && synced.refused.is_empty());
    assert!(phones[0].quil.for_server(&group, false).unwrap().is_empty());

    // The user turns it off while the other phone is away for more than a week.
    phones.iter().for_each(|phone| *phone.route.server_is_up.lock().unwrap() = true);
    for request in phones[0].quil.for_server(&group, true).unwrap() {
        phones[0].route.ask_server(&request).unwrap();
        phones[0].quil.handed_over(&group, &request).unwrap();
    }
    assert!(phones[0].quil.for_server(&group, true).unwrap().is_empty());
    assert!(!phones[0].sync().await.unconfirmed.contains(&group));
    nodes.iter().for_each(StandIn::forget_all);
    phones[1].sync().await;
    phones[1].read(true);
    assert_eq!(phones[1].read, ["read from a node, not confirmed", "still on the nodes"]);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_phone_that_was_off_for_weeks_still_gets_everything() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 2);
    phones[0].send("sent in the first week");
    phones[0].sync().await;
    for day in 1..=20 {
        AHEAD.store(day * DAY, Ordering::SeqCst);
        if day % 7 == 0 {
            nodes.iter().for_each(StandIn::forget_all);
        }
        phones[0].sync().await;
    }
    phones[1].sync().await;
    assert_eq!(phones[1].read, ["sent in the first week"]);

    // Its answer confirms it, so it isn't sent again. Without an answer, a confirmation goes out by itself.
    AHEAD.store(21 * DAY, Ordering::SeqCst);
    phones[1].sync().await;
    phones[0].sync().await;
    nodes.iter().for_each(StandIn::forget_all);
    AHEAD.store(40 * DAY, Ordering::SeqCst);
    phones[0].sync().await;
    assert!(nodes.iter().all(|node| node.messages().is_empty()));
    phones[1].read.clear();
    talk(&mut phones, 1).await;
    AHEAD.store(0, Ordering::SeqCst);
}

#[tokio::test(flavor = "multi_thread")]
async fn each_copy_is_renewed_before_its_node_throws_it_away() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes[..2]), 2);
    nodes[1].set_full(true);
    phones[0].send("hello");
    phones[0].sync().await;
    AHEAD.store(DAY, Ordering::SeqCst);
    nodes[1].set_full(false);
    phones[0].sync().await;
    let copies = || nodes[..2].iter().map(|node| node.messages().len()).collect::<Vec<_>>();
    assert_eq!(copies(), [1, 1]);
    AHEAD.store(2 * DAY + DAY / 2, Ordering::SeqCst);
    phones[0].sync().await;
    phones[0].sync().await;
    assert_eq!(copies(), [2, 1], "the first one is over two days old");
    // Set back, so nobody knows how old they are.
    AHEAD.store(DAY / 2, Ordering::SeqCst);
    phones[0].sync().await;
    phones[0].sync().await;
    assert_eq!(copies(), [3, 2]);
    phones[1].sync().await;
    assert_eq!(phones[1].read, ["hello"]);
    AHEAD.store(0, Ordering::SeqCst);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_node_with_a_wrong_time_hides_nothing() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes[..1]), 1);
    // The last ones are from another phone of the same person, whose clock is a minute behind, and then hours.
    let (minute, hours, days) = (clock() - 60_000, clock() - DAY / 2, clock() - 3 * DAY);
    for (text, time) in [("first", u64::MAX), ("second", i64::MAX as u64 - 1), ("third", minute), ("fourth", hours), ("fifth", days)] {
        if time == days {
            // Everything is only read again every three days.
            AHEAD.store(3 * DAY + 60_000, Ordering::SeqCst);
        }
        phones[0].send(text);
        phones[0].sync().await;
        nodes[0].set_last_time(time);
        phones[1].sync().await;
        assert_eq!(phones[1].read.pop().as_deref(), Some(text));
        phones[1].restart();
        nodes[0].forget_all();
    }
    talk(&mut phones, 1).await;
    AHEAD.store(0, Ordering::SeqCst);
}

#[tokio::test(flavor = "multi_thread")]
async fn nothing_is_sent_before_somebody_asks_for_it() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 2);
    let on_nodes = || nodes.iter().map(|node| node.messages().len()).sum::<usize>();
    let group = phones[0].chat.group.clone();
    phones[0].send("written before a device was removed");
    let received = phones[0].quil.receive(None).await.unwrap();
    assert_eq!((received.to_send.contains(&group), on_nodes()), (true, 0));
    phones[0].quil.send(&group).await.unwrap();
    let sent = on_nodes();
    assert!(sent >= 2);
    let received = phones[0].quil.receive(None).await.unwrap();
    assert_eq!((received.to_send.len(), on_nodes()), (0, sent));
}

#[test]
fn what_the_own_store_refuses_is_never_sent() {
    let node = NodeName { address: "127.0.0.1:1".into(), id: None };
    let mut phones = two_phones(vec![node], 1);
    phones[0].send("hello");
    let group = phones[0].chat.group.clone();
    let message = phones[0].quil.for_server(&group, false).unwrap().pop().unwrap();
    let folder = tempfile::tempdir().unwrap();
    let other = Delivery::open(folder.path(), &Default::default()).unwrap();
    other.set_chat(&phones[0].chat).unwrap();
    let records = rusqlite::Connection::open(folder.path().join("records.sqlite")).unwrap();
    records.execute_batch("CREATE TRIGGER full BEFORE INSERT ON replica_objects BEGIN SELECT RAISE(ABORT, 'full'); END").unwrap();
    assert!(other.exchange(&group, &message).is_err());
    assert!(!other.is_waiting(&group).unwrap());
}

#[tokio::test(flavor = "multi_thread")]
async fn rubbish_in_an_inbox_changes_nothing() {
    let _clock = clock_stays().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 2);
    talk(&mut phones, 1).await;
    let real = nodes[0].messages().pop().unwrap();
    let node = haydn_quil_client::node::Node::connect(
        &nodes[0].address,
        None,
        &haydn_quil_client::identity::FalconPeerIdentity::generate(),
    )
    .await
    .unwrap();
    for (ahead, body) in [(0, vec![]), (1, vec![7; 3_000]), (600_000, real.message.iter().map(|byte| byte ^ 1).collect())] {
        let message = haydn_quil_client::proto::InboxMessage {
            address: real.address.clone(),
            timestamp: clock() + ahead,
            message: body,
            ..Default::default()
        };
        node.put(message).await.unwrap();
    }
    talk(&mut phones, 3).await;
    // More at one moment than fit into one answer.
    let moment = clock() - 1;
    for n in 0..1_100u32 {
        let message = haydn_quil_client::proto::InboxMessage {
            address: real.address.clone(),
            timestamp: moment,
            message: n.to_be_bytes().to_vec(),
            ..Default::default()
        };
        node.put(message).await.unwrap();
    }
    talk(&mut phones, 1).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn a_deleted_chat_leaves_nothing_behind() {
    let _clock = clock_stays().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 2);
    talk(&mut phones, 1).await;
    // Not even before that is its secret in the files.
    for file in std::fs::read_dir(phones[0].folder.path()).unwrap() {
        let held = std::fs::read(file.unwrap().path()).unwrap();
        assert!(!held.windows(64).any(|part| part == phones[0].chat.secret.as_bytes()));
    }
    let group = phones[0].chat.group.clone();
    phones[0].quil.forget_chat(&group).unwrap();
    assert!(phones[0].quil.chats().unwrap().is_empty());
    assert_eq!(phones[0].quil.receive(None).await.unwrap(), Synced::default());
}

#[tokio::test(flavor = "multi_thread")]
async fn a_phone_that_is_closed_before_it_reads_still_knows_of_the_message() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 2);
    let group = phones[0].chat.group.clone();
    talk(&mut phones, 1).await;
    phones[1].read.clear();
    phones[0].send("one");
    phones[0].sync().await;
    assert_eq!(phones[1].quil.receive(None).await.unwrap().news.get(&group), Some(&1));
    phones[1].restart();
    assert_eq!(phones[1].quil.receive(None).await.unwrap().news.get(&group), Some(&1));
    // One more comes in while the first is read.
    phones[0].send("two");
    phones[0].sync().await;
    phones[1].quil.receive(None).await.unwrap();
    phones[1].quil.was_read(&group, 1).unwrap();
    phones[1].sync().await;
    assert_eq!(phones[1].read, ["one", "two"]);
    assert!(phones[1].sync().await.news.is_empty());
}

/// `HAYDN_QUIL_NODES="127.0.0.1:8340 127.0.0.1:8350 127.0.0.1:8360"`
#[tokio::test(flavor = "multi_thread")]
async fn real_nodes_carry_a_chat() {
    let _mine = clock_is_mine().await;
    let nodes = std::env::var("HAYDN_QUIL_NODES").unwrap_or_default();
    let nodes: Vec<NodeName> = nodes.split_whitespace().map(|address| NodeName { address: address.into(), id: None }).collect();
    assert!(nodes.iter().all(|node| node.address.starts_with("127.0.0.1:")), "only nodes on this computer");
    if nodes.is_empty() {
        return println!("skipped: HAYDN_QUIL_NODES names no node");
    }
    let mut phones = two_phones(nodes, 2);
    // Not what another run left there.
    let secret: Vec<u8> = clock().to_be_bytes().repeat(4);
    for phone in &mut phones {
        phone.chat.secret = hex::encode(&secret);
        phone.quil.set_chat(&phone.chat).unwrap();
    }
    let started = std::time::Instant::now();
    talk(&mut phones, 10).await;
    println!("20 messages sent and read in {:?}", started.elapsed());
}

trait Bytes {
    fn id_bytes(&self) -> Vec<u8>;
}

impl Bytes for Chat {
    fn id_bytes(&self) -> Vec<u8> {
        hex::decode(&self.group).unwrap()
    }
}

/// A SOCKS5 proxy that writes down where it was asked to connect.
async fn proxy(asked: Arc<Mutex<Vec<String>>>) -> (String, tokio::task::JoinHandle<()>) {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap().to_string();
    let running = tokio::spawn(async move {
        let mut open = tokio::task::JoinSet::new();
        while let Ok((mut phone, _)) = listener.accept().await {
            let asked = asked.clone();
            open.spawn(async move {
                let mut hello = [0; 3];
                phone.read_exact(&mut hello).await.unwrap();
                assert_eq!(hello, [5, 1, 0]);
                phone.write_all(&[5, 0]).await.unwrap();
                let mut to = [0; 10];
                phone.read_exact(&mut to).await.unwrap();
                assert_eq!(to[..4], [5, 1, 0, 1]);
                let node = format!("{}.{}.{}.{}:{}", to[4], to[5], to[6], to[7], u16::from_be_bytes([to[8], to[9]]));
                asked.lock().unwrap().push(node.clone());
                let mut node = tokio::net::TcpStream::connect(node).await.unwrap();
                phone.write_all(&[5, 0, 0, 1, 0, 0, 0, 0, 0, 0]).await.unwrap();
                let _ = tokio::io::copy_bidirectional(&mut phone, &mut node).await;
            });
        }
    });
    (address, running)
}

#[tokio::test(flavor = "multi_thread")]
async fn with_a_proxy_nothing_goes_around_it() {
    let _clock = clock_stays().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 2);
    talk(&mut phones, 1).await;
    let asked: Arc<Mutex<Vec<String>>> = Default::default();
    let (address, running) = proxy(asked.clone()).await;
    phones.iter().for_each(|phone| phone.quil.set_proxy(Some(address.clone())));
    talk(&mut phones, 2).await;
    let reached: std::collections::BTreeSet<String> = asked.lock().unwrap().iter().cloned().collect();
    assert_eq!(reached, nodes.iter().map(|node| node.address.clone()).collect(), "every node, by way of the proxy");

    // Without the proxy there is no connection at all.
    running.abort();
    let _ = running.await;
    phones.iter().for_each(|phone| phone.quil.network_changed());
    let before: usize = nodes.iter().map(|node| node.messages().len()).sum();
    phones[0].send("stays here");
    let synced = phones[0].sync().await;
    assert_eq!((synced.away.len(), synced.refused.len()), (3, 1));
    assert_eq!(nodes.iter().map(|node| node.messages().len()).sum::<usize>(), before);
}

/// A proxy that doesn't answer, set while both phones ask all the time. From then on no node hears of them.
#[tokio::test(flavor = "multi_thread")]
async fn nothing_opens_without_a_proxy_that_was_just_set() {
    let _clock = clock_stays().await;
    let nodes = three_nodes().await;
    let phones = two_phones(names(&nodes), 2);
    let dead = {
        let taken = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        taken.local_addr().unwrap().to_string()
    };
    let came = || nodes.iter().map(StandIn::connections).sum::<usize>();
    let asking = async {
        loop {
            let _ = tokio::join!(phones[0].quil.receive(None), phones[1].quil.receive(None));
            tokio::task::yield_now().await;
        }
    };
    let changing = async {
        for turn in 0..30u64 {
            phones.iter().for_each(|phone| phone.quil.set_proxy(None));
            let before = came();
            while came() == before {
                tokio::time::sleep(std::time::Duration::from_millis(1)).await;
            }
            tokio::time::sleep(std::time::Duration::from_micros(turn * 100)).await;
            phones.iter().for_each(|phone| phone.quil.set_proxy(Some(dead.clone())));
            // What was already on its way to a node still counts there.
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
            let then = came();
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
            assert_eq!(came(), then, "turn {turn}");
        }
    };
    tokio::select! {
        _ = asking => unreachable!(),
        done = tokio::time::timeout(std::time::Duration::from_secs(60), changing) => done.expect("all turns in time"),
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn whoever_needs_a_node_at_the_same_time_shares_one_connection() {
    let _clock = clock_stays().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes), 3);
    phones[0].send("one");
    let group = phones[0].chat.group.clone();
    // Reading and sending wait for each other only among themselves.
    let (read, sent) = tokio::join!(phones[0].quil.receive(None), phones[0].quil.send(&group));
    assert!(read.unwrap().away.is_empty() && sent.unwrap().away.is_empty());
    let first: Vec<_> = nodes.iter().map(StandIn::connections).collect();
    assert!(first.iter().all(|connections| (15..=17).contains(connections)), "one for each day that is read: {first:?}");
    phones[0].quil.receive(None).await.unwrap();
    assert_eq!(nodes.iter().map(StandIn::connections).collect::<Vec<_>>(), first, "today's stays open, and the others aren't needed");
}

#[tokio::test(flavor = "multi_thread")]
async fn each_day_has_another_inbox_and_nothing_gets_lost_at_midnight() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes[..1]), 1);
    let to_midnight = DAY - clock() % DAY;
    // Written just before midnight, and only read after it, by a phone that never stopped.
    AHEAD.store(to_midnight - 60_000, Ordering::SeqCst);
    talk(&mut phones, 1).await;
    phones[0].send("late");
    phones[0].sync().await;
    AHEAD.store(to_midnight + 60_000, Ordering::SeqCst);
    phones[0].send("early");
    phones[0].sync().await;
    phones[1].sync().await;
    assert_eq!(phones[1].read, ["late", "early"]);
    phones[1].read.clear();
    // Asleep for a few days, in which its own timers may have stood still.
    for day in 1..=3 {
        AHEAD.store(to_midnight + day * DAY + DAY / 2, Ordering::SeqCst);
        phones[0].send(&format!("day {day}"));
        phones[0].sync().await;
    }
    phones[1].sync().await;
    assert_eq!(phones[1].read, ["day 1", "day 2", "day 3"]);
    let inboxes: std::collections::BTreeSet<_> = nodes[0].messages().into_iter().map(|message| message.address).collect();
    assert_eq!(inboxes.len(), 5 + 2, "one for each of five days, and two where the other phone answered and confirmed");
    AHEAD.store(0, Ordering::SeqCst);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_phone_keeps_to_what_a_node_takes_from_one_sender() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes[..1]), 1);
    let group = phones[0].chat.group.clone();
    AHEAD.store(DAY, Ordering::SeqCst);
    for n in 0..125 {
        phones[0].send(&n.to_string());
        phones[0].quil.send(&group).await.unwrap();
    }
    assert_eq!(nodes[0].messages().len(), 120);
    assert!(phones[0].quil.is_waiting(&group).unwrap(), "the rest can go over a server");
    phones[0].restart();
    assert!(!phones[0].quil.send(&group).await.unwrap().refused.is_empty(), "it still knows after a restart");
    AHEAD.store(0, Ordering::SeqCst);
    assert!(!phones[0].quil.send(&group).await.unwrap().refused.is_empty(), "also after the clock was set back");
    AHEAD.store(DAY / 24 + 60_000, Ordering::SeqCst);
    phones[0].quil.send(&group).await.unwrap();
    phones[1].sync().await;
    assert_eq!(phones[1].read, (0..125).map(|n| n.to_string()).collect::<Vec<_>>());
    AHEAD.store(0, Ordering::SeqCst);
}

#[tokio::test(flavor = "multi_thread")]
async fn no_identity_asks_for_the_inboxes_of_two_days() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes[..1]), 1);
    talk(&mut phones, 1).await;
    // Away for days, so that all of them are read.
    AHEAD.store(5 * DAY, Ordering::SeqCst);
    talk(&mut phones, 1).await;
    phones[0].restart();
    phones[0].sync().await;
    assert_eq!(nodes[0].most_asked_by_one(), 1);
    AHEAD.store(0, Ordering::SeqCst);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_clock_that_was_wrong_for_a_while_does_not_keep_a_chat_off_the_nodes() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes[..1]), 1);
    nodes[0].set_clock(Some(clock()));
    let group = phones[0].chat.group.clone();
    AHEAD.store(DAY, Ordering::SeqCst);
    phones[0].send("from tomorrow");
    phones[0].quil.send(&group).await.unwrap();
    assert!(phones[0].quil.is_waiting(&group).unwrap());
    AHEAD.store(0, Ordering::SeqCst);
    nodes[0].set_clock(Some(clock()));
    phones[0].send("from today");
    phones[0].quil.send(&group).await.unwrap();
    assert!(!phones[0].quil.is_waiting(&group).unwrap());
    phones[1].sync().await;
    assert_eq!(phones[1].read, ["from tomorrow", "from today"]);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_chat_with_a_silent_node_does_not_take_the_turn_of_the_others() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let mut phones = two_phones(names(&nodes[..1]), 1);
    talk(&mut phones, 1).await;
    // It is the first one that is read.
    let silent = loop {
        let [other, _] = two_phones(names(&nodes[1..2]), 1);
        if other.chat.group < phones[1].chat.group {
            break other.chat;
        }
    };
    phones[1].quil.set_chat(&silent).unwrap();
    nodes[1].set_silent(true);
    AHEAD.store(2 * DAY, Ordering::SeqCst);
    for _ in 0..2 {
        phones[1].sync().await;
    }
    phones[1].read.clear();
    // The other phone's clock is behind, so only a look at all days finds this.
    AHEAD.store(0, Ordering::SeqCst);
    phones[0].send("from another day");
    phones[0].sync().await;
    AHEAD.store(2 * DAY, Ordering::SeqCst);
    phones[1].sync().await;
    assert!(phones[1].read.is_empty());
    AHEAD.store(5 * DAY + 60_000, Ordering::SeqCst);
    for _ in 0..2 {
        phones[1].sync().await;
    }
    assert_eq!(phones[1].read, ["from another day"]);
    AHEAD.store(0, Ordering::SeqCst);
}

/// Both ends of a letterbox, the owner's first.
fn letterbox(nodes: &[StandIn], one_way: bool) -> [(Arc<Delivery>, Chat, tempfile::TempDir); 2] {
    [true, false].map(|owner| {
        let folder = tempfile::tempdir().unwrap();
        let quil = Arc::new(Delivery::open_with_clock(folder.path(), &Default::default(), clock).unwrap());
        let chat = Chat {
            group: "1b".repeat(32), config: String::new(), secret: "2b".repeat(32), owner, nodes: names(nodes), copies: 2, letters: true, one_way,
        };
        quil.set_chat(&chat).unwrap();
        (quil, chat, folder)
    })
}

#[tokio::test(flavor = "multi_thread")]
async fn two_phones_without_a_chat_can_write_letters() {
    let _clock = clock_stays().await;
    let nodes = three_nodes().await;
    let [(anna, chat, _a), (ben, _, _b)] = letterbox(&nodes, false);
    let letters = [b"small".to_vec(), vec![7; 150_000]];
    for letter in letters.iter().chain(&letters) {
        anna.post(&chat.group, letter).unwrap();
    }
    anna.send(&chat.group).await.unwrap();
    // One node has gone since.
    nodes[0].set_silent(true);
    let mut got = ben.receive(None).await.unwrap();
    if got.unread.contains(&chat.group) {
        got = ben.receive(None).await.unwrap();
    }
    assert_eq!(got.news.get(&chat.group), Some(&2));
    let found = ben.letters(&chat.group).unwrap();
    assert_eq!(found.iter().map(|(_, letter)| letter.clone()).collect::<Vec<_>>(), letters);
    ben.took(&chat.group, found[0].0).unwrap();
    assert_eq!(ben.letters(&chat.group).unwrap(), found[1..]);
    // Numbers aren't used again.
    ben.took(&chat.group, found[1].0).unwrap();
    anna.post(&chat.group, b"one more").unwrap();
    anna.send(&chat.group).await.unwrap();
    ben.receive(None).await.unwrap();
    assert!(ben.letters(&chat.group).unwrap()[0].0 > found[1].0);
    // The answer says that they arrived.
    ben.post(&chat.group, b"answer").unwrap();
    ben.send(&chat.group).await.unwrap();
    anna.receive(None).await.unwrap();
    assert_eq!(anna.letters(&chat.group).unwrap()[0].1, b"answer");
    assert!(anna.send(&chat.group).await.unwrap().thin.is_empty());
    // What was taken doesn't come back.
    ben.receive(None).await.unwrap();
    assert_eq!(ben.letters(&chat.group).unwrap().len(), 1);
    ben.forget_chat(&chat.group).unwrap();
    assert!(ben.letters(&chat.group).unwrap().is_empty());
    assert!(ben.post(&chat.group, b"more").is_err());
}

/// Everybody in a group writes into the same letterbox, so more can wait there than a phone holds at once.
#[tokio::test(flavor = "multi_thread")]
async fn a_full_letterbox_goes_on_where_it_stopped() {
    let _clock = clock_stays().await;
    let nodes = three_nodes().await;
    let [(anna, chat, _a), (ben, _, _b)] = letterbox(&nodes, true);
    let letters: Vec<Vec<u8>> = (0..150u8).map(|n| vec![n; 3_000]).collect();
    for some in letters.chunks(10) {
        some.iter().for_each(|letter| anna.post(&chat.group, letter).unwrap());
        assert!(anna.send(&chat.group).await.unwrap().refused.is_empty());
    }
    let mut found = Vec::new();
    for round in 0..3 {
        let read = ben.receive(None).await.unwrap();
        assert_eq!(read.unread.contains(&chat.group), round < 2, "round {round}");
        let some = ben.letters(&chat.group).unwrap();
        assert!(some.len() <= 64);
        ben.took(&chat.group, some.last().unwrap().0).unwrap();
        found.extend(some.into_iter().map(|(_, letter)| letter));
    }
    found.sort();
    assert_eq!(found, letters);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_letterbox_that_goes_one_way_believes_nobody() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let [(anna, chat, _a), (ben, _, _b)] = letterbox(&nodes, true);
    let [_, (thief, theirs, _c)] = letterbox(&nodes, true);
    anna.post(&chat.group, b"a device was removed").unwrap();
    anna.send(&chat.group).await.unwrap();
    // Somebody who has the secret says that it arrived.
    thief.forget_chat(&chat.group).unwrap();
    thief.set_chat(&Chat { one_way: false, ..theirs.clone() }).unwrap();
    thief.receive(None).await.unwrap();
    assert_eq!(thief.letters(&chat.group).unwrap().len(), 1);
    thief.post(&chat.group, b"I have it").unwrap();
    thief.send(&chat.group).await.unwrap();
    assert_eq!(anna.receive(None).await.unwrap(), Synced::default());
    // So it still comes after the nodes have thrown the first one away.
    nodes.iter().for_each(StandIn::forget_all);
    AHEAD.store(9 * DAY, Ordering::SeqCst);
    assert!(ben.receive(None).await.unwrap().news.is_empty());
    anna.send(&chat.group).await.unwrap();
    ben.receive(None).await.unwrap();
    let found = ben.letters(&chat.group).unwrap();
    assert_eq!(found[0].1, b"a device was removed");
    ben.took(&chat.group, found[0].0).unwrap();
    // Ben never writes anything himself, and what comes again is not new.
    AHEAD.store(12 * DAY, Ordering::SeqCst);
    let before: usize = nodes.iter().map(|node| node.messages().len()).sum();
    assert!(ben.receive(None).await.unwrap().to_send.is_empty());
    assert_eq!(nodes.iter().map(|node| node.messages().len()).sum::<usize>(), before);
    anna.send(&chat.group).await.unwrap();
    ben.receive(None).await.unwrap();
    assert!(ben.letters(&chat.group).unwrap().is_empty());
    AHEAD.store(0, Ordering::SeqCst);
}

/// Whoever changed something may be off for days after that, so nothing sends it again.
#[tokio::test(flavor = "multi_thread")]
async fn a_letter_is_still_found_after_days_away() {
    let _mine = clock_is_mine().await;
    let nodes = three_nodes().await;
    let [(anna, chat, _a), (slept, _, _b)] = letterbox(&nodes, true);
    let [_, (stopped, theirs, folder)] = letterbox(&nodes, true);
    for phone in [&slept, &stopped] {
        phone.receive(None).await.unwrap();
    }
    drop(stopped);
    AHEAD.store(DAY, Ordering::SeqCst);
    anna.post(&chat.group, b"a device was removed").unwrap();
    anna.send(&chat.group).await.unwrap();
    AHEAD.store(6 * DAY, Ordering::SeqCst);
    let secrets = [(theirs.group.clone(), theirs.secret.clone())].into();
    let restarted = Arc::new(Delivery::open_with_clock(folder.path(), &secrets, clock).unwrap());
    for phone in [slept, restarted] {
        // The phone counts how many said it, because one alone could hide it.
        assert_eq!(phone.receive(None).await.unwrap().read_from.get(&chat.group), Some(&3));
        assert_eq!(phone.letters(&chat.group).unwrap().len(), 1);
    }
    AHEAD.store(0, Ordering::SeqCst);
}

async fn both_twice(phones: &mut [Phone; 2]) {
    for _ in 0..2 {
        for phone in phones.iter_mut() {
            phone.sync().await;
        }
    }
}

/// Somebody waits while a chat is set up, so each step only brings one copy and only looks where the other phone writes now.
#[tokio::test(flavor = "multi_thread")]
async fn a_chat_is_set_up_with_quick_looks_and_loses_nothing() {
    let _clock = clock_stays().await;
    let nodes = three_nodes().await;
    let (mut phones, ids) = two_strangers(names(&nodes), 2);
    phones.iter_mut().for_each(Phone::move_to_nodes);
    let group = phones[0].chat.group.clone();
    for phone in &phones {
        phone.quil.prepare(&group).await.unwrap();
    }
    let plan = InventoryPlan::new(&ids).unwrap();
    for publisher in plan.publishers() {
        let letters = provision(&mut phones, &ids, &plan, publisher);
        for _ in 0..2 {
            for phone in phones.iter_mut() {
                phone.quil.receive_new(&group).await.unwrap();
                phone.read(false);
                phone.quil.send_first(&group).await.unwrap();
                assert!(!phone.quil.is_waiting(&group).unwrap());
            }
        }
        accept(&mut phones, &ids, letters);
    }
    phones[0].device.change_members(&ids, Policy::None).unwrap();
    // The next usual round brings the second copies, and reads what the quick ones left out.
    let sent = phones[0].quil.send(&group).await.unwrap();
    assert!(sent.thin.is_empty() && sent.refused.is_empty(), "{sent:?}");
    both_twice(&mut phones).await;
    phones[1].device.sync().unwrap();
    talk(&mut phones, 2).await;
    for phone in &phones {
        assert!(phone.route.asked_server.lock().unwrap().is_empty());
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn a_chat_can_be_set_up_over_nodes_alone() {
    let _clock = clock_stays().await;
    let nodes = three_nodes().await;
    let (mut phones, ids) = two_strangers(names(&nodes), 2);
    phones.iter_mut().for_each(Phone::move_to_nodes);
    let plan = InventoryPlan::new(&ids).unwrap();
    for publisher in plan.publishers() {
        let letters = provision(&mut phones, &ids, &plan, publisher);
        // The records first, because the letters only say where they are.
        both_twice(&mut phones).await;
        accept(&mut phones, &ids, letters);
        both_twice(&mut phones).await;
    }
    phones[0].device.change_members(&ids, Policy::None).unwrap();
    phones[0].sync().await;
    phones[1].sync().await;
    phones[1].device.sync().unwrap();
    talk(&mut phones, 2).await;
    for phone in &phones {
        assert!(phone.route.asked_server.lock().unwrap().is_empty());
    }
    let sizes: Vec<usize> = nodes.iter().flat_map(|node| node.messages()).map(|message| message.message.len()).collect();
    println!("{} packets, {} KB", sizes.len(), sizes.iter().sum::<usize>() / 1024);
}
