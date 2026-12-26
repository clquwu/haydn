//! Minimal zero-protoc protobuf codecs for Quilibrium `DispatchService` and `AppShardService`
//!.

use thiserror::Error;

/// gRPC service paths registered on TCP 8340.
pub const PATH_PUT_INBOX_MESSAGE: &str = "/quilibrium.node.global.pb.DispatchService/PutInboxMessage";
pub const PATH_GET_INBOX_MESSAGES: &str = "/quilibrium.node.global.pb.DispatchService/GetInboxMessages";
pub const PATH_GET_SHARD_VERTEX: &str = "/quilibrium.node.global.pb.AppShardService/GetShardVertex";

#[derive(Debug, Error, PartialEq, Eq)]
pub enum ProtoError {
    #[error("truncated protobuf field")]
    Truncated,
    #[error("invalid protobuf wire type")]
    InvalidWireType,
    #[error("too many messages in one answer")]
    TooMany,
}

/// `quilibrium.node.channel.pb.InboxMessage`
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct InboxMessage {
    pub address: Vec<u8>,              // field 1 (bytes)
    pub timestamp: u64,                // field 2 (uint64 ms)
    pub ephemeral_public_key: Vec<u8>, // field 3 (bytes)
    pub message: Vec<u8>,              // field 4 (bytes)
}

impl InboxMessage {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::new();
        encode_bytes_field(&mut out, 1, &self.address);
        encode_varint_field(&mut out, 2, self.timestamp);
        encode_bytes_field(&mut out, 3, &self.ephemeral_public_key);
        encode_bytes_field(&mut out, 4, &self.message);
        out
    }

    pub fn decode(mut buf: &[u8]) -> Result<Self, ProtoError> {
        let mut msg = Self::default();
        while !buf.is_empty() {
            let tag = read_varint(&mut buf)?;
            let field = tag >> 3;
            let wire = tag & 0x07;
            match (field, wire) {
                (1, 2) => msg.address = read_bytes(&mut buf)?.to_vec(),
                (2, 0) => msg.timestamp = read_varint(&mut buf)?,
                (3, 2) => msg.ephemeral_public_key = read_bytes(&mut buf)?.to_vec(),
                (4, 2) => msg.message = read_bytes(&mut buf)?.to_vec(),
                (_, w) => skip_field(&mut buf, w)?,
            }
        }
        Ok(msg)
    }
}

/// `quilibrium.node.channel.pb.InboxMessagePut`
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InboxMessagePut {
    pub message: InboxMessage, // field 1
}

impl InboxMessagePut {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::new();
        let inner = self.message.encode();
        encode_bytes_field(&mut out, 1, &inner);
        out
    }

    pub fn decode(mut buf: &[u8]) -> Result<Self, ProtoError> {
        let mut message = InboxMessage::default();
        while !buf.is_empty() {
            match read_varint(&mut buf)? {
                0x0a => message = InboxMessage::decode(read_bytes(&mut buf)?)?,
                tag => skip_field(&mut buf, tag & 7)?,
            }
        }
        Ok(Self { message })
    }
}

/// `quilibrium.node.channel.pb.InboxMessageRequest`
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct InboxMessageRequest {
    pub filter: Vec<u8>,          // field 1 (3 bytes, required)
    pub message_id: Vec<u8>,      // field 2 (optional)
    pub address: Vec<u8>,         // field 3 (optional; omit for privacy!)
    pub from_timestamp: u64,      // field 4 (uint64 ms)
    pub to_timestamp: u64,        // field 5 (uint64 ms, 0 = unbounded)
}

impl InboxMessageRequest {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::new();
        encode_bytes_field(&mut out, 1, &self.filter);
        encode_bytes_field(&mut out, 2, &self.message_id);
        encode_bytes_field(&mut out, 3, &self.address);
        encode_varint_field(&mut out, 4, self.from_timestamp);
        encode_varint_field(&mut out, 5, self.to_timestamp);
        out
    }

    pub fn decode(mut buf: &[u8]) -> Result<Self, ProtoError> {
        let mut request = Self::default();
        while !buf.is_empty() {
            let tag = read_varint(&mut buf)?;
            match (tag >> 3, tag & 7) {
                (1, 2) => request.filter = read_bytes(&mut buf)?.to_vec(),
                (2, 2) => request.message_id = read_bytes(&mut buf)?.to_vec(),
                (3, 2) => request.address = read_bytes(&mut buf)?.to_vec(),
                (4, 0) => request.from_timestamp = read_varint(&mut buf)?,
                (5, 0) => request.to_timestamp = read_varint(&mut buf)?,
                (_, wire) => skip_field(&mut buf, wire)?,
            }
        }
        Ok(request)
    }
}

/// A node puts up to 1000 into one answer.
const MOST_MESSAGES: usize = 20_000;

/// `quilibrium.node.channel.pb.InboxMessageResponse`
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct InboxMessageResponse {
    pub messages: Vec<InboxMessage>, // repeated field 1
}

impl InboxMessageResponse {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::new();
        for m in &self.messages {
            let inner = m.encode();
            encode_bytes_field(&mut out, 1, &inner);
        }
        out
    }

    pub fn decode(mut buf: &[u8]) -> Result<Self, ProtoError> {
        let mut resp = Self::default();
        while !buf.is_empty() {
            let tag = read_varint(&mut buf)?;
            let field = tag >> 3;
            let wire = tag & 0x07;
            match (field, wire) {
                (1, 2) => {
                    let b = read_bytes(&mut buf)?;
                    // Empty ones take two bytes here and a hundred in memory.
                    if resp.messages.len() >= MOST_MESSAGES {
                        return Err(ProtoError::TooMany);
                    }
                    resp.messages.push(InboxMessage::decode(b)?);
                }
                (_, w) => skip_field(&mut buf, w)?,
            }
        }
        Ok(resp)
    }
}

/// Hard ceiling for a single decoded gRPC message frame (4 MiB, matching Dispatch read cap).
pub const GRPC_MAX_FRAME_BYTES: usize = 4 * 1024 * 1024;

/// Wrap a protobuf payload into a 5-byte uncompressed gRPC message frame (`0x00 || len(u32 BE) || payload`).
pub fn grpc_frame_encode(payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(5 + payload.len());
    out.push(0); // uncompressed
    out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    out.extend_from_slice(payload);
    out
}

/// Bounded incremental gRPC frame decoder supporting fragmented and coalesced transport streams.
/// Returns:
/// - `Ok(None)` when more stream bytes are needed,
/// - `Ok(Some((payload, consumed_bytes)))` for one complete frame,
/// - `Err(...)` if compressed flag != 0 or frame length exceeds `max_payload_bytes`.
pub fn grpc_frame_decode_incremental(
    buf: &[u8],
    max_payload_bytes: usize,
) -> Result<Option<(&[u8], usize)>, ProtoError> {
    if buf.len() < 5 {
        return Ok(None);
    }
    if buf[0] != 0 {
        return Err(ProtoError::InvalidWireType);
    }
    let len = usize::try_from(u32::from_be_bytes(buf[1..5].try_into().unwrap()))
        .map_err(|_| ProtoError::Truncated)?;
    if len > max_payload_bytes {
        return Err(ProtoError::InvalidWireType);
    }
    let end = 5usize.checked_add(len).ok_or(ProtoError::Truncated)?;
    if buf.len() < end {
        return Ok(None);
    }
    Ok(Some((&buf[5..end], end)))
}

/// Unwrap one exact 5-byte gRPC message frame (rejecting truncated, oversized, or trailing bytes).
pub fn grpc_frame_decode(frame: &[u8]) -> Result<&[u8], ProtoError> {
    let Some((payload, consumed)) = grpc_frame_decode_incremental(frame, GRPC_MAX_FRAME_BYTES)?
    else {
        return Err(ProtoError::Truncated);
    };
    if consumed != frame.len() {
        return Err(ProtoError::InvalidWireType);
    }
    Ok(payload)
}

fn encode_varint(out: &mut Vec<u8>, mut v: u64) {
    loop {
        let mut b = (v & 0x7f) as u8;
        v >>= 7;
        if v != 0 {
            b |= 0x80;
        }
        out.push(b);
        if v == 0 {
            break;
        }
    }
}

fn encode_varint_field(out: &mut Vec<u8>, field: u32, v: u64) {
    if v == 0 {
        return;
    }
    encode_varint(out, (field as u64) << 3);
    encode_varint(out, v);
}

fn encode_bytes_field(out: &mut Vec<u8>, field: u32, bytes: &[u8]) {
    if bytes.is_empty() {
        return;
    }
    encode_varint(out, ((field as u64) << 3) | 2);
    encode_varint(out, bytes.len() as u64);
    out.extend_from_slice(bytes);
}

fn read_varint(buf: &mut &[u8]) -> Result<u64, ProtoError> {
    let mut result = 0u64;
    let mut shift = 0u32;
    loop {
        if buf.is_empty() || shift >= 64 {
            return Err(ProtoError::Truncated);
        }
        let b = buf[0];
        *buf = &buf[1..];
        // reject 10th-byte overflow bits (> 0x01 when shift == 63)
        if shift == 63 && (b & 0xfe) != 0 {
            return Err(ProtoError::Truncated);
        }
        result |= ((b & 0x7f) as u64) << shift;
        if (b & 0x80) == 0 {
            return Ok(result);
        }
        shift += 7;
    }
}

fn read_bytes<'a>(buf: &mut &'a [u8]) -> Result<&'a [u8], ProtoError> {
    let len = usize::try_from(read_varint(buf)?).map_err(|_| ProtoError::Truncated)?;
    if buf.len() < len {
        return Err(ProtoError::Truncated);
    }
    let slice = &buf[..len];
    *buf = &buf[len..];
    Ok(slice)
}

fn skip_field(buf: &mut &[u8], wire: u64) -> Result<(), ProtoError> {
    match wire {
        0 => {
            read_varint(buf)?;
            Ok(())
        }
        1 => {
            if buf.len() < 8 {
                return Err(ProtoError::Truncated);
            }
            *buf = &buf[8..];
            Ok(())
        }
        2 => {
            read_bytes(buf)?;
            Ok(())
        }
        5 => {
            if buf.len() < 4 {
                return Err(ProtoError::Truncated);
            }
            *buf = &buf[4..];
            Ok(())
        }
        _ => Err(ProtoError::InvalidWireType),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dispatch_protobuf_and_grpc_framing_round_trip() {
        let msg = InboxMessage {
            address: vec![0x12; 32],
            timestamp: 1_765_960_123_456,
            ephemeral_public_key: vec![0x34; 32],
            message: b"coppice-bundle-ciphertext".to_vec(),
        };
        let resp = InboxMessageResponse {
            messages: vec![msg.clone()],
        };
        let framed = grpc_frame_encode(&resp.encode());
        let unwrapped = grpc_frame_decode(&framed).unwrap();
        let decoded = InboxMessageResponse::decode(unwrapped).unwrap();
        assert_eq!(decoded.messages, vec![msg]);
        let empty = |count: usize| InboxMessageResponse::decode(&[0x0a, 0].repeat(count)).map(|resp| resp.messages.len());
        assert_eq!(empty(MOST_MESSAGES), Ok(MOST_MESSAGES));
        assert_eq!(empty(MOST_MESSAGES + 1), Err(ProtoError::TooMany));

        // incremental decoder handles fragmented, combined, truncated, and oversized frames
        let f1 = grpc_frame_encode(b"alpha");
        let f2 = grpc_frame_encode(b"beta");
        assert!(grpc_frame_decode_incremental(&f1[..3], 1024).unwrap().is_none());
        assert!(grpc_frame_decode_incremental(&f1[..7], 1024).unwrap().is_none());
        let mut combined = Vec::new();
        combined.extend_from_slice(&f1);
        combined.extend_from_slice(&f2);
        let (p1, n1) = grpc_frame_decode_incremental(&combined, 1024).unwrap().unwrap();
        assert_eq!(p1, b"alpha");
        let (p2, n2) = grpc_frame_decode_incremental(&combined[n1..], 1024).unwrap().unwrap();
        assert_eq!(p2, b"beta");
        assert_eq!(n1 + n2, combined.len());
        assert!(grpc_frame_decode(&combined).is_err()); // strict single-frame rejects trailing bytes
        assert!(grpc_frame_decode_incremental(&f1, 4).is_err()); // rejects oversized frame
    }
}
