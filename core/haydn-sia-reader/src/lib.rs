//! Reads one file from the hosts of the Sia network. The phone talks to them directly, so they see its IP address.
//! What it gets is still encrypted by the sender's phone.
//!
//! A server gives out a ticket for the file: where its pieces are, the key with which the server put them there, and
//! a token for each host with which the server pays. The kit from the Sia Foundation expects an indexer that hands out
//! hosts and tokens. Here that is a small server inside this program, which only answers with what is in the ticket.

#[cfg(target_os = "android")]
mod android;

use base64::engine::general_purpose::URL_SAFE;
use base64::Engine;
use rand_core::RngCore;
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use sia_storage::{DownloadOptions, EncryptionKey, Object, SharedSdk, Slab};
use std::net::{IpAddr, SocketAddr};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;

/// A file of 25 MB is in one block, and it can lie across two.
const MAX_SLABS: usize = 4;
const MAX_HOSTS: usize = 200;
const LOOKUP: Duration = Duration::from_secs(5);
/// Each is about 1 MiB in memory.
const PARTS_AT_ONCE: usize = 8;

#[derive(Debug, thiserror::Error, PartialEq, Eq)]
pub enum Error {
    #[error("The ticket for this file is not valid")]
    Ticket,
    #[error("The file is larger than expected")]
    TooLarge,
    #[error("The Sia hosts didn't send the file")]
    Hosts,
    #[error("The Sia hosts sent something else")]
    Damaged,
    #[error("Reading from Sia took too long")]
    TooSlow,
    #[error("{0}")]
    Other(&'static str),
}

pub type Result<T> = std::result::Result<T, Error>;

#[derive(Deserialize)]
struct Ticket {
    v: u8,
    size: u64,
    data_key: String,
    slabs: Vec<Slab>,
    hosts: Vec<Value>,
}

pub struct Limits {
    pub bytes: u64,
    pub time: Duration,
    /// Hosts in the own network are only for tests. A server must not make the phone talk to the devices around it.
    pub own_network: bool,
}

/// Reads the file and compares it with `sha256`, the one its sender gave.
pub async fn read(ticket: &str, sha256: &str, limits: &Limits) -> Result<Vec<u8>> {
    let ticket: Ticket = serde_json::from_str(ticket).map_err(|_| Error::Ticket)?;
    let length = ticket.slabs.iter().map(|slab| u64::from(slab.length)).sum::<u64>();
    if ticket.v != 1 || ticket.size != length || ticket.slabs.is_empty() || ticket.slabs.len() > MAX_SLABS || ticket.hosts.len() > MAX_HOSTS {
        return Err(Error::Ticket);
    }
    if ticket.size > limits.bytes {
        return Err(Error::TooLarge);
    }
    let key: [u8; 32] = URL_SAFE.decode(&ticket.data_key).ok().and_then(|key| key.try_into().ok()).ok_or(Error::Ticket)?;
    let object = Object::less_safe_new(EncryptionKey::from(key), ticket.slabs, None);
    let data = tokio::time::timeout(limits.time, fetch(object, ticket.hosts, ticket.size, limits.own_network))
        .await
        .map_err(|_| Error::TooSlow)??;
    if hex::encode(Sha256::digest(&data)) != sha256.to_ascii_lowercase() {
        return Err(Error::Damaged);
    }
    Ok(data)
}

async fn fetch(object: Object, hosts: Vec<Value>, size: u64, own_network: bool) -> Result<Vec<u8>> {
    let mut lookups = tokio::task::JoinSet::new();
    for host in hosts {
        lookups.spawn(with_addresses(host, own_network));
    }
    let hosts: Vec<Value> = lookups.join_all().await.into_iter().flatten().collect();

    let listener = TcpListener::bind(("127.0.0.1", 0)).await.map_err(|_| Error::Other("No room for a connection"))?;
    let port = listener.local_addr().map_err(|_| Error::Other("No room for a connection"))?.port();
    // Other apps on the phone can reach this port too, but they don't know the path.
    let mut secret = [0u8; 32];
    rand_core::OsRng.fill_bytes(&mut secret);
    let path = hex::encode(secret);
    rand_core::OsRng.fill_bytes(&mut secret);
    let url = format!("http://127.0.0.1:{port}/{path}/");
    let work = async {
        let kit = SharedSdk::connect(url.as_str(), secret).await.map_err(|_| Error::Hosts)?;
        let options = DownloadOptions { max_buffered_chunks: Some(PARTS_AT_ONCE), ..Default::default() };
        let file = kit.download(&object, options).map_err(|_| Error::Hosts)?;
        let mut data = Vec::with_capacity(size as usize);
        file.take(size + 1).read_to_end(&mut data).await.map_err(|_| Error::Hosts)?;
        if data.len() as u64 == size { Ok(data) } else { Err(Error::Hosts) }
    };
    tokio::select! {
        done = work => done,
        () = answer(listener, &path, json!(hosts).to_string()) => Err(Error::Other("No room for a connection")),
    }
}

/// Tells the kit which hosts there are, and nobody else.
async fn answer(listener: TcpListener, path: &str, hosts: String) {
    let wanted = format!("GET /{path}/shared/hosts?");
    while let Ok((mut stream, _)) = listener.accept().await {
        let mut asked = Vec::new();
        let read = async {
            while !asked.ends_with(b"\r\n\r\n") && asked.len() < 8192 {
                if stream.read_buf(&mut asked).await.unwrap_or(0) == 0 {
                    break;
                }
            }
        };
        let _ = tokio::time::timeout(Duration::from_secs(2), read).await;
        let said = if asked.starts_with(wanted.as_bytes()) {
            format!("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{hosts}", hosts.len())
        } else {
            "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_string()
        };
        let _ = tokio::time::timeout(Duration::from_secs(2), stream.write_all(said.as_bytes())).await;
        let _ = stream.shutdown().await;
    }
}

/// The host with the addresses its name stands for, so what was checked is also what gets called.
async fn with_addresses(mut host: Value, own_network: bool) -> Option<Value> {
    let mut found: Vec<SocketAddr> = Vec::new();
    for address in host["addresses"].as_array()?.iter().filter(|a| a["protocol"] == "siamux").take(4) {
        let name = address["address"].as_str()?.to_string();
        if let Ok(Ok(all)) = tokio::time::timeout(LOOKUP, tokio::net::lookup_host(name)).await {
            found.extend(all.filter(|a| own_network || is_public(a.ip())).take(4));
        }
    }
    if found.is_empty() {
        return None;
    }
    host["addresses"] = found.iter().map(|a| json!({ "protocol": "siamux", "address": a.to_string() })).collect();
    // The kit wants these, but doesn't need them for reading.
    for (name, usual) in [("countryCode", json!("")), ("latitude", json!(0.0)), ("longitude", json!(0.0)), ("goodForUpload", json!(false))] {
        if host[name].is_null() {
            host[name] = usual;
        }
    }
    Some(host)
}

fn is_public(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(ip) => {
            let [a, b, c, _] = ip.octets();
            !(ip.is_private()
                || ip.is_loopback()
                || ip.is_link_local()
                || ip.is_multicast()
                || ip.is_documentation()
                || a == 0
                || a >= 240
                || (a == 100 && (64..128).contains(&b))
                || (a == 198 && (18..20).contains(&b))
                || (a, b, c) == (192, 0, 0))
        }
        // Only 2000::/3 is given out. The rest of these carry an IPv4 address in them, or are for documents.
        IpAddr::V6(ip) => {
            let s = ip.segments();
            (s[0] & 0xe000) == 0x2000 && s[0] != 0x2002 && !(s[0] == 0x2001 && (s[1] == 0 || s[1] == 0xdb8))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn limits() -> Limits {
        Limits { bytes: 1_000, time: Duration::from_secs(2), own_network: false }
    }

    fn ticket(size: u64, length: u32, address: &str) -> String {
        let key = "ed25519:d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a";
        json!({
            "v": 1, "size": size, "sha256": "", "data_key": URL_SAFE.encode([1u8; 32]), "valid_until_ms": 0,
            "slabs": [{ "version": 1, "encryptionKey": URL_SAFE.encode([2u8; 32]), "minShards": 1, "offset": 0, "length": length,
                "sectors": [{ "root": "cd".repeat(32), "hostKey": key }] }],
            "hosts": [{ "publicKey": key, "addresses": [{ "protocol": "siamux", "address": address }],
                "token": { "hostKey": key, "account": key, "validUntil": "2099-01-01T00:00:00Z", "signature": "00".repeat(64) } }],
        })
        .to_string()
    }

    #[tokio::test]
    async fn a_ticket_must_fit_the_file() {
        assert_eq!(read("{}", "", &limits()).await, Err(Error::Ticket));
        assert_eq!(read(&ticket(11, 10, "127.0.0.1:1"), "", &limits()).await, Err(Error::Ticket));
        assert_eq!(read(&ticket(1_001, 1_001, "127.0.0.1:1"), "", &limits()).await, Err(Error::TooLarge));
    }

    /// The server could otherwise make a phone knock on every device at home.
    #[tokio::test]
    async fn a_host_in_the_own_network_is_never_called() {
        let device = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = device.local_addr().unwrap().to_string();
        assert_eq!(read(&ticket(10, 10, &address), "", &limits()).await, Err(Error::Hosts));
        assert!(tokio::time::timeout(Duration::from_millis(100), device.accept()).await.is_err());

        let allowed = Limits { own_network: true, ..limits() };
        let ticket = ticket(10, 10, &address);
        let (read, called) = tokio::join!(read(&ticket, "", &allowed), tokio::time::timeout(Duration::from_secs(1), device.accept()));
        assert!(read.is_err() && called.is_ok());
    }

    #[test]
    fn only_addresses_of_the_internet_are_public() {
        for ip in ["10.0.2.2", "192.168.1.1", "172.20.0.1", "169.254.1.1", "100.100.1.1", "127.0.0.1", "0.0.0.0", "224.0.0.1", "255.255.255.255", "::1", "fe80::1", "fd00::1", "::ffff:10.0.0.1", "64:ff9b::a00:1", "2002:a00:1::"] {
            assert!(!is_public(ip.parse().unwrap()), "{ip}");
        }
        for ip in ["1.1.1.1", "100.128.0.1", "172.32.0.1", "2a01:4f8::1"] {
            assert!(is_public(ip.parse().unwrap()), "{ip}");
        }
    }
}
