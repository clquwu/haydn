//! What lies in an inbox: one or more pieces of encrypted chat records, sealed again with a key that only the two phones
//! of the chat have. A node sees the time, the inbox, and which of a few sizes it has.

use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::XChaCha20Poly1305;
use rand_core::{OsRng, RngCore};
use sha2::{Digest, Sha256};

pub type ItemId = [u8; 16];

const VERSION: u8 = 2;
const NONCE: usize = 24;
const TAG: usize = 16;
/// One node takes 64 KiB with the address and time around it.
pub const ROOM: usize = haydn_quil_client::node::MAX_MESSAGE - 64 - NONCE - TAG;
const HEAD: usize = 4;
/// Everything is filled up to one of these, so that its size says little about what is in it.
const SIZES: [usize; 6] = [2 << 10, 4 << 10, 8 << 10, 16 << 10, 32 << 10, ROOM + NONCE + TAG];
pub const PART_HEAD: usize = 16 + 2 + 2 + 1 + 4;
pub const MOST_ACKS: usize = 200;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Part {
    pub item: ItemId,
    pub index: u16,
    pub total: u16,
    pub kind: u8,
    pub bytes: Vec<u8>,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Packet {
    /// Items that the other phone sent and this one has.
    pub got: Vec<ItemId>,
    pub parts: Vec<Part>,
}

/// One direction of a chat on one day. The next day it has another inbox, so that nobody can follow a chat for long.
#[derive(Clone)]
pub struct Lane {
    pub inbox: [u8; 32],
    key: [u8; 32],
}

impl Lane {
    /// `from_owner`: what the chat's owner writes. The other person writes into the other lane.
    /// `day` counts the days since 1970 in UTC.
    pub fn new(secret: &[u8; 32], from_owner: bool, day: u64) -> Self {
        let derive = |name: &[u8]| -> [u8; 32] {
            Sha256::new().chain_update(name).chain_update([from_owner as u8]).chain_update(day.to_be_bytes()).chain_update(secret).finalize().into()
        };
        let mut inbox = derive(b"haydn quilibrium inbox/2");
        // Nodes put every other address into one big heap.
        inbox[0] = inbox[0] & 0x3f | 1;
        Self { inbox, key: derive(b"haydn quilibrium key/2") }
    }

    pub fn seal(&self, packet: &Packet) -> Vec<u8> {
        let mut plain = vec![VERSION, packet.got.len() as u8];
        plain.extend((packet.parts.len() as u16).to_be_bytes());
        packet.got.iter().for_each(|item| plain.extend(item));
        for part in &packet.parts {
            plain.extend(part.item);
            plain.extend(part.index.to_be_bytes());
            plain.extend(part.total.to_be_bytes());
            plain.push(part.kind);
            plain.extend((part.bytes.len() as u32).to_be_bytes());
            plain.extend(&part.bytes);
        }
        let size = SIZES.into_iter().find(|size| *size >= NONCE + plain.len() + TAG).unwrap_or(NONCE + plain.len() + TAG);
        plain.resize(size - NONCE - TAG, 0);
        let mut sealed = vec![0; NONCE];
        OsRng.fill_bytes(&mut sealed);
        let cipher = XChaCha20Poly1305::new(&self.key.into());
        let body = cipher.encrypt(sealed[..].into(), Payload { msg: &plain, aad: &self.inbox }).expect("fits in memory");
        sealed.extend(body);
        sealed
    }

    /// `None` for anything that the other phone didn't write.
    pub fn open(&self, sealed: &[u8]) -> Option<Packet> {
        let (nonce, body) = sealed.split_at_checked(NONCE)?;
        let cipher = XChaCha20Poly1305::new(&self.key.into());
        let plain = cipher.decrypt(nonce.into(), Payload { msg: body, aad: &self.inbox }).ok()?;
        let mut rest = &plain[..];
        let head = take(&mut rest, HEAD)?;
        if head[0] != VERSION {
            return None;
        }
        let mut packet = Packet::default();
        for _ in 0..head[1] {
            packet.got.push(take(&mut rest, 16)?.try_into().ok()?);
        }
        for _ in 0..u16::from_be_bytes([head[2], head[3]]) {
            let head = take(&mut rest, PART_HEAD)?;
            let number = |at: usize| u16::from_be_bytes([head[at], head[at + 1]]);
            let length = u32::from_be_bytes(head[21..].try_into().ok()?) as usize;
            let part = Part {
                item: head[..16].try_into().ok()?,
                index: number(16),
                total: number(18),
                kind: head[20],
                bytes: take(&mut rest, length)?.to_vec(),
            };
            if part.index >= part.total {
                return None;
            }
            packet.parts.push(part);
        }
        rest.iter().all(|byte| *byte == 0).then_some(packet)
    }
}

fn take<'a>(from: &mut &'a [u8], length: usize) -> Option<&'a [u8]> {
    let (taken, rest) = from.split_at_checked(length)?;
    *from = rest;
    Some(taken)
}

pub fn item_id(kind: u8, bytes: &[u8]) -> ItemId {
    let hash = Sha256::new().chain_update(b"haydn quilibrium item/1").chain_update([kind]).chain_update(bytes).finalize();
    hash[..16].try_into().unwrap()
}

/// Puts the items into as few packets as possible. Large ones are cut. The second value says which items are complete
/// once that packet has arrived.
pub fn pack(got: &[ItemId], items: &[(ItemId, u8, Vec<u8>)]) -> Vec<(Packet, Vec<ItemId>)> {
    let got = &got[..got.len().min(MOST_ACKS)];
    let mut packets = vec![(Packet { got: got.to_vec(), parts: Vec::new() }, Vec::new())];
    let mut room = ROOM - HEAD - got.len() * 16;
    for (item, kind, bytes) in items {
        // Only what doesn't fit into an empty packet is cut.
        let most = ROOM - HEAD - PART_HEAD;
        let total = bytes.len().div_ceil(most).max(1) as u16;
        for index in 0..total {
            let start = index as usize * most;
            let piece = &bytes[start..bytes.len().min(start + most)];
            if PART_HEAD + piece.len() > room {
                packets.push(Default::default());
                room = ROOM - HEAD;
            }
            room -= PART_HEAD + piece.len();
            let (packet, complete) = packets.last_mut().unwrap();
            packet.parts.push(Part { item: *item, index, total, kind: *kind, bytes: piece.to_vec() });
            if index + 1 == total {
                complete.push(*item);
            }
        }
    }
    packets.retain(|(packet, _)| !packet.got.is_empty() || !packet.parts.is_empty());
    packets
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_other_phone_can_write_into_a_lane() {
        let lane = Lane::new(&[7; 32], true, 20_000);
        let packet = Packet {
            got: vec![[1; 16], [2; 16]],
            parts: vec![Part { item: [3; 16], index: 0, total: 1, kind: 1, bytes: b"record".to_vec() }],
        };
        let sealed = lane.seal(&packet);
        assert_eq!(lane.open(&sealed), Some(packet));
        assert_ne!(lane.seal(&Packet::default()), lane.seal(&Packet::default()));
        for other in [Lane::new(&[7; 32], false, 20_000), Lane::new(&[8; 32], true, 20_000), Lane::new(&[7; 32], true, 20_001)] {
            assert_ne!(other.inbox, lane.inbox);
            assert_eq!(other.open(&sealed), None);
        }
        for at in [0, 30, sealed.len() - 1] {
            let mut changed = sealed.clone();
            changed[at] ^= 1;
            assert_eq!(lane.open(&changed), None);
        }
        assert_eq!(lane.open(&[]), None);
        assert!(lane.inbox[0] <= 0x3f);
    }

    #[test]
    fn a_packet_has_one_of_a_few_sizes() {
        let lane = Lane::new(&[7; 32], true, 20_000);
        let mut sizes = std::collections::BTreeSet::new();
        for length in (0..ROOM - HEAD - PART_HEAD).step_by(997).chain([ROOM - HEAD - PART_HEAD]) {
            let part = Part { item: [3; 16], index: 0, total: 1, kind: 1, bytes: vec![0; length] };
            let packet = Packet { got: vec![[1; 16]; usize::from(length < 60_000)], parts: vec![part] };
            let sealed = lane.seal(&packet);
            sizes.insert(sealed.len());
            assert_eq!(lane.open(&sealed), Some(packet));
        }
        assert_eq!(sizes.into_iter().collect::<Vec<_>>(), SIZES);
    }

    #[test]
    fn small_items_share_a_packet_and_large_ones_are_cut() {
        let lane = Lane::new(&[7; 32], true, 20_000);
        let small: Vec<_> = (0..20u8).map(|n| ([n; 16], 1, vec![n; 2_000])).collect();
        let packets = pack(&[[9; 16]], &small);
        assert_eq!(packets.len(), 1);
        assert_eq!(packets[0].1.len(), 20);

        let large = vec![([1; 16], 1, vec![1; 200_000]), ([2; 16], 0, vec![]), ([3; 16], 1, vec![3; 50])];
        let packets = pack(&vec![[9; 16]; 500], &large);
        assert_eq!(packets.iter().flat_map(|(_, complete)| complete).count(), 3);
        let mut bytes: Vec<u8> = Vec::new();
        for (packet, _) in &packets {
            let sealed = lane.seal(packet);
            assert!(sealed.len() + 64 <= haydn_quil_client::node::MAX_MESSAGE, "{}", sealed.len());
            assert_eq!(lane.open(&sealed).as_ref(), Some(packet));
            packet.parts.iter().filter(|part| part.item == [1; 16]).for_each(|part| bytes.extend(&part.bytes));
        }
        assert_eq!(bytes, large[0].2);
        assert!(pack(&[], &[]).is_empty());
    }
}
