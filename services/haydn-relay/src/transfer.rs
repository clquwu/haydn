//! Transfer-time memory accounting and stall protection for the relay's HTTP edge.
//!
//! The aggregate memory budget only bounds resident memory if a reservation follows the bytes
//! it pays for, and if a peer that stops (or nearly stops) transferring cannot keep those
//! bytes resident forever. Three pieces enforce that:
//!
//! - [`PermitGuardedBody`] ties the reservation to the response bytes themselves, so it is
//!   released when the last byte has been written to the socket (or the connection is dropped),
//!   not when the body is handed to the HTTP stack's write queue.
//! - [`WriteStallGuard`] closes a connection whose peer stops reading a response, or drains it
//!   too slowly, which releases whatever that response still holds.
//! - [`read_body_within`] bounds how long a request body may take to arrive.
//!
//! Privacy rule: nothing here logs or records peers, addresses, bodies or timings.

use axum::body::{Body, Bytes, HttpBody};
use std::future::Future;
use std::io;
use std::pin::Pin;
use std::sync::Arc;
use std::task::{ready, Context, Poll};
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio::sync::OwnedSemaphorePermit;
use tokio::time::{Instant, Sleep};

/// Bounds on how long one HTTP transfer may hold relay memory.
///
/// A transfer gets a fixed grace period plus time earned by the bytes it has actually moved
/// at `min_bytes_per_sec`. A slow but real link therefore finishes however large the object
/// is, while a peer that moves almost nothing is cut off soon after the grace period.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TransferLimits {
    /// Longest gap between two chunks of a request body.
    pub request_body_idle: Duration,
    /// Time a request body may take whatever its size, before earned time is added.
    pub request_body_grace: Duration,
    /// Longest time a response write may make no progress at all.
    pub response_write_stall: Duration,
    /// Time buffered response bytes may stay unsent after the peer first blocks, before
    /// earned time is added.
    pub response_drain_grace: Duration,
    /// Slowest sustained rate that is still served. 0 earns no time: each grace period is
    /// then a fixed deadline.
    pub min_bytes_per_sec: u32,
}

impl Default for TransferLimits {
    fn default() -> Self {
        Self {
            request_body_idle: Duration::from_secs(30),
            request_body_grace: Duration::from_secs(60),
            response_write_stall: Duration::from_secs(30),
            response_drain_grace: Duration::from_secs(60),
            min_bytes_per_sec: 16 * 1024,
        }
    }
}

impl TransferLimits {
    /// How long a transfer that has moved `bytes` may have taken so far.
    fn allowance(&self, grace: Duration, bytes: u64) -> Duration {
        match self.min_bytes_per_sec {
            0 => grace,
            rate => grace.saturating_add(Duration::from_millis(
                bytes.saturating_mul(1000) / u64::from(rate),
            )),
        }
    }
}

/// Largest slice of a response handed to the HTTP stack at once. The stack stops asking for
/// more while its write queue is full, so a peer that is not reading leaves the rest of the
/// response (and its reservation) with the body instead of in an unaccounted queue.
pub(crate) const RESPONSE_CHUNK_BYTES: usize = 64 * 1024;

/// A slice of response bytes that keeps the memory reservation alive for as long as the slice
/// itself is alive, including while it waits in the connection's write queue.
struct AdmittedChunk {
    data: Bytes,
    _permit: Arc<OwnedSemaphorePermit>,
}

impl AsRef<[u8]> for AdmittedChunk {
    fn as_ref(&self) -> &[u8] {
        &self.data
    }
}

/// Response body that holds a weighted memory permit until every response byte has been
/// written or dropped.
pub(crate) struct PermitGuardedBody {
    inner: Body,
    pending: Bytes,
    permit: Arc<OwnedSemaphorePermit>,
}

impl PermitGuardedBody {
    pub(crate) fn new(inner: Body, permit: OwnedSemaphorePermit) -> Self {
        Self {
            inner,
            pending: Bytes::new(),
            permit: Arc::new(permit),
        }
    }
}

impl HttpBody for PermitGuardedBody {
    type Data = Bytes;
    type Error = axum::Error;

    fn poll_frame(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<Option<Result<http_body::Frame<Self::Data>, Self::Error>>> {
        let this = &mut *self;
        loop {
            if !this.pending.is_empty() {
                let take = this.pending.len().min(RESPONSE_CHUNK_BYTES);
                let chunk = Bytes::from_owner(AdmittedChunk {
                    data: this.pending.split_to(take),
                    _permit: this.permit.clone(),
                });
                return Poll::Ready(Some(Ok(http_body::Frame::data(chunk))));
            }
            match ready!(Pin::new(&mut this.inner).poll_frame(cx)) {
                Some(Ok(frame)) => match frame.into_data() {
                    Ok(data) => this.pending = data,
                    Err(other) => return Poll::Ready(Some(Ok(other))),
                },
                other => return Poll::Ready(other),
            }
        }
    }

    fn is_end_stream(&self) -> bool {
        self.pending.is_empty() && self.inner.is_end_stream()
    }

    fn size_hint(&self) -> http_body::SizeHint {
        let inner = self.inner.size_hint();
        let pending = self.pending.len() as u64;
        let mut hint = http_body::SizeHint::new();
        hint.set_lower(inner.lower().saturating_add(pending));
        if let Some(upper) = inner.upper() {
            hint.set_upper(upper.saturating_add(pending));
        }
        hint
    }
}

/// Why a request body could not be read.
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum BodyReadError {
    /// The peer sent nothing for too long, or took too long overall.
    TimedOut,
    /// The body is larger than the route accepts.
    TooLarge,
    /// The reservation callback refused more memory.
    Refused,
    /// The connection failed.
    Broken,
}

/// Read a whole request body, calling `admit(total_bytes_so_far)` after every chunk so the
/// caller reserves memory only for bytes that have actually arrived. A peer that announces a
/// body and then sends nothing therefore holds no reservation while it waits to time out.
pub(crate) async fn read_body_within(
    mut body: Body,
    max_bytes: usize,
    limits: &TransferLimits,
    mut admit: impl FnMut(usize) -> bool,
) -> Result<Bytes, BodyReadError> {
    let started = Instant::now();
    // A chunk is a slice of one of the HTTP stack's read buffers and keeps that whole buffer
    // allocated, so chunks are never collected: a body sent a few bytes at a time would pin
    // far more memory than its length. Only a sole first chunk is kept as it is; from the
    // second chunk on everything is copied into one growing buffer and the chunks are dropped.
    let mut sole: Option<Bytes> = None;
    let mut joined: Vec<u8> = Vec::new();
    let mut total = 0usize;
    loop {
        let deadline = instant_after(
            started,
            limits.allowance(limits.request_body_grace, total as u64),
        );
        let wait = instant_after(Instant::now(), limits.request_body_idle).min(deadline);
        let next = std::future::poll_fn(|cx| Pin::new(&mut body).poll_frame(cx));
        let frame = match tokio::time::timeout_at(wait, next).await {
            Err(_) => return Err(BodyReadError::TimedOut),
            Ok(None) => break,
            Ok(Some(Err(_))) => return Err(BodyReadError::Broken),
            Ok(Some(Ok(frame))) => frame,
        };
        let Ok(data) = frame.into_data() else {
            continue;
        };
        if data.is_empty() {
            continue;
        }
        total = total.saturating_add(data.len());
        if total > max_bytes {
            return Err(BodyReadError::TooLarge);
        }
        if !admit(total) {
            return Err(BodyReadError::Refused);
        }
        if total == data.len() {
            sole = Some(data);
            continue;
        }
        if let Some(first) = sole.take() {
            joined.extend_from_slice(&first);
        }
        joined.extend_from_slice(&data);
    }
    Ok(sole.unwrap_or_else(|| Bytes::from(joined)))
}

/// `start + after`, saturating instead of panicking on an oversized configured duration.
fn instant_after(start: Instant, after: Duration) -> Instant {
    const FAR: Duration = Duration::from_secs(365 * 24 * 60 * 60);
    start.checked_add(after.min(FAR)).unwrap_or(start)
}

/// Bytes that keep `hold` (a concurrency permit) alive until the last copy of them is dropped,
/// i.e. until the response carrying them has been written or abandoned.
pub(crate) fn bytes_holding<H: Send + 'static>(data: Vec<u8>, hold: H) -> Bytes {
    struct Held<H> {
        data: Vec<u8>,
        _hold: H,
    }
    impl<H> AsRef<[u8]> for Held<H> {
        fn as_ref(&self) -> &[u8] {
            &self.data
        }
    }
    Bytes::from_owner(Held { data, _hold: hold })
}

/// Connection wrapper that fails a write when the peer stops reading.
///
/// Two clocks run only while a write is blocked:
/// - *stall*: no byte was accepted for `response_write_stall`;
/// - *drain*: since the peer first blocked, the HTTP stack's write queue has not emptied within
///   `response_drain_grace` plus the time earned by the bytes the peer has accepted since
///   then. This catches a peer that reads a byte at a time without cutting off a slow link.
///
/// The HTTP stack flushes the connection only once its queue is empty, so a flush ends the
/// drain clock. An idle keep-alive connection has no blocked write and is never timed out here.
pub struct WriteStallGuard<T> {
    inner: T,
    limits: TransferLimits,
    blocked_since: Option<Instant>,
    backlog_since: Option<Instant>,
    backlog_bytes: u64,
    timer: Option<Pin<Box<Sleep>>>,
}

impl<T> WriteStallGuard<T> {
    pub fn new(inner: T, limits: &TransferLimits) -> Self {
        Self {
            inner,
            limits: *limits,
            blocked_since: None,
            backlog_since: None,
            backlog_bytes: 0,
            timer: None,
        }
    }

    fn progressed(&mut self, written: &io::Result<usize>) {
        self.blocked_since = None;
        if let (Some(_), Ok(n)) = (self.backlog_since, written) {
            self.backlog_bytes = self.backlog_bytes.saturating_add(*n as u64);
        }
    }

    fn drained(&mut self) {
        self.blocked_since = None;
        self.backlog_since = None;
        self.backlog_bytes = 0;
        self.timer = None;
    }

    fn poll_blocked<R>(&mut self, cx: &mut Context<'_>) -> Poll<io::Result<R>> {
        let now = Instant::now();
        let blocked = *self.blocked_since.get_or_insert(now);
        let backlog = *self.backlog_since.get_or_insert(now);
        let drain = self
            .limits
            .allowance(self.limits.response_drain_grace, self.backlog_bytes);
        let wake = instant_after(blocked, self.limits.response_write_stall)
            .min(instant_after(backlog, drain));
        let timer = match &mut self.timer {
            Some(timer) => {
                timer.as_mut().reset(wake);
                timer
            }
            none => none.insert(Box::pin(tokio::time::sleep_until(wake))),
        };
        match timer.as_mut().poll(cx) {
            Poll::Ready(()) => Poll::Ready(Err(io::Error::new(
                io::ErrorKind::TimedOut,
                "peer stopped reading the response",
            ))),
            Poll::Pending => Poll::Pending,
        }
    }
}

impl<T: AsyncRead + Unpin> AsyncRead for WriteStallGuard<T> {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_read(cx, buf)
    }
}

impl<T: AsyncWrite + Unpin> AsyncWrite for WriteStallGuard<T> {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        match Pin::new(&mut self.inner).poll_write(cx, buf) {
            Poll::Ready(result) => {
                self.progressed(&result);
                Poll::Ready(result)
            }
            Poll::Pending => self.poll_blocked(cx),
        }
    }

    fn poll_write_vectored(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        bufs: &[io::IoSlice<'_>],
    ) -> Poll<io::Result<usize>> {
        match Pin::new(&mut self.inner).poll_write_vectored(cx, bufs) {
            Poll::Ready(result) => {
                self.progressed(&result);
                Poll::Ready(result)
            }
            Poll::Pending => self.poll_blocked(cx),
        }
    }

    // Must stay vectored for a vectored stream: the HTTP stack then queues response chunks by
    // reference, which is what keeps `AdmittedChunk` reservations exact.
    fn is_write_vectored(&self) -> bool {
        self.inner.is_write_vectored()
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        match Pin::new(&mut self.inner).poll_flush(cx) {
            Poll::Ready(result) => {
                self.drained();
                Poll::Ready(result)
            }
            Poll::Pending => self.poll_blocked(cx),
        }
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        match Pin::new(&mut self.inner).poll_shutdown(cx) {
            Poll::Ready(result) => Poll::Ready(result),
            Poll::Pending => self.poll_blocked(cx),
        }
    }
}

/// Listener whose connections are wrapped in [`WriteStallGuard`].
pub struct StallGuardListener<L> {
    inner: L,
    limits: TransferLimits,
}

impl<L> StallGuardListener<L> {
    pub fn new(inner: L, limits: TransferLimits) -> Self {
        Self { inner, limits }
    }
}

impl<L: axum::serve::Listener> axum::serve::Listener for StallGuardListener<L> {
    type Io = WriteStallGuard<L::Io>;
    type Addr = L::Addr;

    async fn accept(&mut self) -> (Self::Io, Self::Addr) {
        let (io, addr) = self.inner.accept().await;
        (WriteStallGuard::new(io, &self.limits), addr)
    }

    fn local_addr(&self) -> io::Result<Self::Addr> {
        self.inner.local_addr()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::future::poll_fn;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::sync::Semaphore;

    /// Fixed deadlines: no time is earned by transferred bytes.
    fn limits(stall_ms: u64, drain_ms: u64) -> TransferLimits {
        TransferLimits {
            request_body_idle: Duration::from_millis(stall_ms),
            request_body_grace: Duration::from_millis(drain_ms),
            response_write_stall: Duration::from_millis(stall_ms),
            response_drain_grace: Duration::from_millis(drain_ms),
            min_bytes_per_sec: 0,
        }
    }

    fn rated(stall_ms: u64, grace_ms: u64, min_bytes_per_sec: u32) -> TransferLimits {
        TransferLimits {
            min_bytes_per_sec,
            ..limits(stall_ms, grace_ms)
        }
    }

    async fn next_data(body: &mut PermitGuardedBody) -> Option<Bytes> {
        loop {
            let frame = poll_fn(|cx| Pin::new(&mut *body).poll_frame(cx)).await?;
            if let Ok(data) = frame.unwrap().into_data() {
                return Some(data);
            }
        }
    }

    /// R1-H3: the reservation must outlive the body for as long as response bytes are still
    /// queued for a peer that has not read them.
    #[tokio::test]
    async fn response_reservation_is_held_until_the_last_chunk_is_dropped() {
        let budget = Arc::new(Semaphore::new(10));
        let permit = budget.clone().try_acquire_many_owned(8).unwrap();
        let payload: Vec<u8> = (0..300_000u32).map(|i| i as u8).collect();
        let mut body = PermitGuardedBody::new(Body::from(payload.clone()), permit);
        assert_eq!(body.size_hint().exact(), Some(payload.len() as u64));
        assert!(!body.is_end_stream());

        let mut chunks = Vec::new();
        while let Some(chunk) = next_data(&mut body).await {
            assert!(!chunk.is_empty() && chunk.len() <= RESPONSE_CHUNK_BYTES);
            chunks.push(chunk);
        }
        assert!(body.is_end_stream());
        assert_eq!(chunks.len(), payload.len().div_ceil(RESPONSE_CHUNK_BYTES));
        assert_eq!(chunks.concat(), payload);

        // The HTTP stack drops a finished body while its chunks still wait in the write queue.
        drop(body);
        assert_eq!(budget.available_permits(), 2, "queued bytes must keep the reservation");
        let last = chunks.pop().unwrap();
        drop(chunks);
        assert_eq!(budget.available_permits(), 2, "one unsent chunk still holds it");
        drop(last);
        assert_eq!(budget.available_permits(), 10);
    }

    #[tokio::test]
    async fn dropping_an_unsent_response_releases_its_reservation() {
        let budget = Arc::new(Semaphore::new(4));
        let permit = budget.clone().try_acquire_many_owned(4).unwrap();
        let mut body = PermitGuardedBody::new(Body::from(vec![7u8; 200_000]), permit);
        let first = next_data(&mut body).await.unwrap();
        assert_eq!(budget.available_permits(), 0);
        drop(first);
        assert_eq!(budget.available_permits(), 0, "the rest is still unsent");
        drop(body);
        assert_eq!(budget.available_permits(), 4);
    }

    #[tokio::test(start_paused = true)]
    async fn a_peer_that_never_reads_is_cut_off_after_the_stall_timeout() {
        let (server, _client) = tokio::io::duplex(1024);
        let mut guarded = WriteStallGuard::new(server, &limits(5_000, 60_000));
        let started = Instant::now();
        let err = guarded.write_all(&[0u8; 64 * 1024]).await.unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::TimedOut);
        let waited = started.elapsed();
        assert!(waited >= Duration::from_secs(5) && waited < Duration::from_secs(6), "{waited:?}");
    }

    #[tokio::test(start_paused = true)]
    async fn a_peer_that_drips_is_cut_off_at_the_drain_deadline() {
        let (server, mut client) = tokio::io::duplex(1024);
        let mut guarded = WriteStallGuard::new(server, &limits(5_000, 20_000));
        let reader = tokio::spawn(async move {
            // One byte every 4 s never trips the 5 s stall clock on its own.
            let mut byte = [0u8; 1];
            loop {
                tokio::time::sleep(Duration::from_secs(4)).await;
                if client.read_exact(&mut byte).await.is_err() {
                    break;
                }
            }
        });
        let started = Instant::now();
        let err = guarded.write_all(&[0u8; 64 * 1024]).await.unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::TimedOut);
        let waited = started.elapsed();
        assert!(waited >= Duration::from_secs(20) && waited < Duration::from_secs(25), "{waited:?}");
        drop(guarded);
        reader.await.unwrap();
    }

    #[tokio::test(start_paused = true)]
    async fn a_slow_but_draining_peer_and_an_idle_connection_are_left_alone() {
        let (server, mut client) = tokio::io::duplex(1024);
        let mut guarded = WriteStallGuard::new(server, &limits(5_000, 20_000));
        let reader = tokio::spawn(async move {
            let mut received = 0usize;
            let mut buf = [0u8; 1024];
            loop {
                tokio::time::sleep(Duration::from_secs(1)).await;
                match client.read(&mut buf).await {
                    Ok(0) | Err(_) => return received,
                    Ok(n) => received += n,
                }
            }
        });
        // Each response blocks for a while, drains, and is flushed.
        for _ in 0..3 {
            guarded.write_all(&[1u8; 8 * 1024]).await.unwrap();
            guarded.flush().await.unwrap();
            // Idle far longer than both clocks between responses.
            tokio::time::sleep(Duration::from_secs(120)).await;
        }
        guarded.shutdown().await.unwrap();
        drop(guarded);
        assert_eq!(reader.await.unwrap(), 3 * 8 * 1024);
    }

    #[tokio::test(start_paused = true)]
    async fn request_body_reader_reserves_as_bytes_arrive_and_times_out_idle_senders() {
        let test_limits = limits(5_000, 20_000);

        // A complete body is returned and admitted cumulatively.
        let mut seen = Vec::new();
        let body = Body::from(vec![3u8; 100]);
        let bytes = read_body_within(body, 1024, &test_limits, |total| {
            seen.push(total);
            true
        })
        .await
        .unwrap();
        assert_eq!((bytes.len(), seen), (100, vec![100]));

        // Too large, and refused by the reservation callback.
        let too_large = read_body_within(Body::from(vec![0u8; 2048]), 1024, &test_limits, |_| true).await;
        assert_eq!(too_large.unwrap_err(), BodyReadError::TooLarge);
        let refused = read_body_within(Body::from(vec![0u8; 512]), 1024, &test_limits, |_| false).await;
        assert_eq!(refused.unwrap_err(), BodyReadError::Refused);

        // A sender that announces a body and never sends it is never admitted and times out.
        let (tx, rx) = tokio::sync::mpsc::channel::<Result<Bytes, io::Error>>(1);
        let stalled = Body::new(ChannelBody(rx));
        let started = Instant::now();
        let mut admitted = false;
        let result = read_body_within(stalled, 1024, &test_limits, |_| {
            admitted = true;
            true
        })
        .await;
        assert_eq!(result.unwrap_err(), BodyReadError::TimedOut);
        assert!(!admitted);
        assert_eq!(started.elapsed(), Duration::from_secs(5));
        drop(tx);

        // A sender that trickles within the idle limit still hits the total deadline.
        let (tx, rx) = tokio::sync::mpsc::channel::<Result<Bytes, io::Error>>(1);
        let trickle = tokio::spawn(async move {
            loop {
                tokio::time::sleep(Duration::from_secs(4)).await;
                if tx.send(Ok(Bytes::from_static(b"x"))).await.is_err() {
                    break;
                }
            }
        });
        let started = Instant::now();
        let result = read_body_within(Body::new(ChannelBody(rx)), 1024, &test_limits, |_| true).await;
        assert_eq!(result.unwrap_err(), BodyReadError::TimedOut);
        assert_eq!(started.elapsed(), Duration::from_secs(20));
        trickle.await.unwrap();
    }

    /// A body sent a few bytes at a time must not keep every chunk (and the read buffer each
    /// one pins) alive until the body is complete.
    #[tokio::test(start_paused = true)]
    async fn request_body_reader_does_not_retain_small_chunks() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        struct Tracked(Vec<u8>, Arc<AtomicUsize>);
        impl AsRef<[u8]> for Tracked {
            fn as_ref(&self) -> &[u8] {
                &self.0
            }
        }
        impl Drop for Tracked {
            fn drop(&mut self) {
                self.1.fetch_sub(1, Ordering::SeqCst);
            }
        }

        let live = Arc::new(AtomicUsize::new(0));
        let (tx, rx) = tokio::sync::mpsc::channel::<Result<Bytes, io::Error>>(1);
        let reader = tokio::spawn(async move {
            read_body_within(Body::new(ChannelBody(rx)), 1 << 20, &limits(5_000, 600_000), |_| true).await
        });
        let mut expected = Vec::new();
        for i in 0..5_000u32 {
            live.fetch_add(1, Ordering::SeqCst);
            let chunk = vec![i as u8, (i >> 8) as u8];
            expected.extend_from_slice(&chunk);
            tx.send(Ok(Bytes::from_owner(Tracked(chunk, live.clone())))).await.unwrap();
        }
        // Let the reader take the last chunk; the body is still open.
        tokio::time::sleep(Duration::from_millis(10)).await;
        assert_eq!(live.load(Ordering::SeqCst), 0, "chunks must be copied out and dropped");
        drop(tx);
        assert_eq!(reader.await.unwrap().unwrap(), expected);
        assert_eq!(bytes_holding(vec![1, 2, 3], ()).as_ref(), &[1, 2, 3]);
    }

    #[tokio::test(start_paused = true)]
    async fn oversized_limits_saturate_instead_of_panicking() {
        let huge = TransferLimits {
            request_body_idle: Duration::MAX,
            request_body_grace: Duration::MAX,
            response_write_stall: Duration::MAX,
            response_drain_grace: Duration::MAX,
            min_bytes_per_sec: 1,
        };
        let body = read_body_within(Body::from(vec![1u8; 10]), 16, &huge, |_| true).await;
        assert_eq!(body.unwrap().len(), 10);
        let (server, mut client) = tokio::io::duplex(64);
        let mut guarded = WriteStallGuard::new(server, &huge);
        let writer = tokio::spawn(async move { guarded.write_all(&[0u8; 1024]).await });
        tokio::time::sleep(Duration::from_secs(3600)).await;
        let mut sink = vec![0u8; 1024];
        client.read_exact(&mut sink).await.unwrap();
        writer.await.unwrap().unwrap();
    }

    /// A link that is slow but keeps up the minimum rate finishes long after the grace period;
    /// one that falls below it is cut off once its earned time runs out.
    #[tokio::test(start_paused = true)]
    async fn request_bodies_earn_time_at_the_minimum_rate() {
        // 1000 B/s minimum, 10 s grace, 5 s idle.
        let rate_limits = rated(5_000, 10_000, 1_000);
        async fn send_at(bytes_per_sec: usize, total: usize, limits: TransferLimits) -> (Result<Bytes, BodyReadError>, Duration) {
            let (tx, rx) = tokio::sync::mpsc::channel::<Result<Bytes, io::Error>>(1);
            let sender = tokio::spawn(async move {
                let mut sent = 0;
                while sent < total {
                    tokio::time::sleep(Duration::from_secs(1)).await;
                    if tx.send(Ok(Bytes::from(vec![9u8; bytes_per_sec]))).await.is_err() {
                        return;
                    }
                    sent += bytes_per_sec;
                }
            });
            let started = Instant::now();
            let result = read_body_within(Body::new(ChannelBody(rx)), 1 << 20, &limits, |_| true).await;
            let took = started.elapsed();
            sender.abort();
            (result, took)
        }

        // 1200 B/s for 60 s: six times the grace period, never cut off.
        let (ok, took) = send_at(1_200, 72_000, rate_limits).await;
        assert_eq!(ok.unwrap().len(), 72_000);
        assert_eq!(took, Duration::from_secs(60));

        // 500 B/s: after t seconds it has earned t/2, so it is cut off once 10 + t/2 falls
        // behind the clock, just before the 20 s mark.
        let (cut, took) = send_at(500, 72_000, rate_limits).await;
        assert_eq!(cut.unwrap_err(), BodyReadError::TimedOut);
        assert!(took >= Duration::from_secs(19) && took <= Duration::from_secs(20), "{took:?}");
    }

    #[tokio::test(start_paused = true)]
    async fn response_drain_earns_time_at_the_minimum_rate() {
        // 1000 B/s minimum, 10 s grace, 5 s stall.
        async fn read_at(bytes_per_sec: usize) -> (io::Result<()>, Duration) {
            let (server, mut client) = tokio::io::duplex(1024);
            let mut guarded = WriteStallGuard::new(server, &rated(5_000, 10_000, 1_000));
            let reader = tokio::spawn(async move {
                let mut buf = vec![0u8; bytes_per_sec];
                loop {
                    tokio::time::sleep(Duration::from_secs(1)).await;
                    if client.read_exact(&mut buf).await.is_err() {
                        break;
                    }
                }
            });
            let started = Instant::now();
            let result = async {
                guarded.write_all(&[0u8; 64 * 1024]).await?;
                guarded.flush().await
            }
            .await;
            let took = started.elapsed();
            reader.abort();
            (result, took)
        }

        // 1024 B/s: 64 KiB takes about a minute, far past the grace period, and completes.
        let (ok, took) = read_at(1024).await;
        ok.unwrap();
        assert!(took >= Duration::from_secs(60) && took < Duration::from_secs(66), "{took:?}");

        // 400 B/s: cut off when 10 s + bytes/1000 falls behind the clock, about 17 s in.
        let (cut, took) = read_at(400).await;
        assert_eq!(cut.unwrap_err().kind(), io::ErrorKind::TimedOut);
        assert!(took >= Duration::from_secs(15) && took < Duration::from_secs(20), "{took:?}");
    }

    struct ChannelBody(tokio::sync::mpsc::Receiver<Result<Bytes, io::Error>>);

    impl HttpBody for ChannelBody {
        type Data = Bytes;
        type Error = io::Error;

        fn poll_frame(
            mut self: Pin<&mut Self>,
            cx: &mut Context<'_>,
        ) -> Poll<Option<Result<http_body::Frame<Bytes>, io::Error>>> {
            self.0
                .poll_recv(cx)
                .map(|item| item.map(|result| result.map(http_body::Frame::data)))
        }
    }
}
