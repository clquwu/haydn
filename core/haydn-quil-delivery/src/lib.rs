//! Carries Haydn chats over Quilibrium.
//!
//! An inbox of a node only keeps messages for a week. A chat needs more than that: who is in it, which records belong
//! together, and a place in the list of messages. So each phone keeps the encrypted records of its chats itself, in the
//! same small store that a delivery server has. The chat's endpoint talks to that one, also without a network. What it
//! adds goes to inboxes on several nodes, and from there into the other phone's store.
//!
//! Nodes don't copy messages to each other, so a phone writes to [`Chat::copies`] of them and reads from all.

#[cfg(target_os = "android")]
mod android;
pub mod blind;
pub mod packet;
mod store;
mod sync;

pub use store::{merge, Chat, Delivery, NodeName, Reply};
pub use sync::Synced;

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("storage: {0}")]
    Storage(#[from] rusqlite::Error),
    #[error("chat: {0}")]
    Chat(#[from] coppice::Error),
    #[error("{0}")]
    Other(&'static str),
}

pub type Result<T> = std::result::Result<T, Error>;
