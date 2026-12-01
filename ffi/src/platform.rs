//! the foreign platform a host supplies, with its blob store, state store and sockets

use crate::bytes::Bytes;
use rmapi::FileHash;
use rmapi::platform::{BodyFailure, HashedResponse, Method, Received, Request, Response};
use std::collections::HashSet;
use std::fmt::{self, Debug, Display, Formatter};
use std::num::NonZeroUsize;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

/// an http method
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiMethod {
    /// a read
    Get,
    /// a blob or root write
    Put,
    /// registration, authentication and ingestion
    Post,
}

/// one request header
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiHeader {
    /// the header's name
    pub name: String,
    /// its value
    pub value: String,
}

/// a request for the platform to send
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiRequest {
    /// the method
    pub method: FfiMethod,
    /// the full url
    pub url: String,
    /// the headers to send, in order
    pub headers: Vec<FfiHeader>,
    /// the body to send, if any
    pub body: Option<Bytes>,
    /// whether the request may be sent again after it got no answer
    pub retryable: bool,
    /// whether only the status is wanted, so the body is not read
    pub status_only: bool,
}

/// the response to a request
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiResponse {
    /// the http status
    pub status: u16,
    /// the body, empty for a `status_only` request
    pub body: Bytes,
}

/// the outcome of one request of a batch
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiOutcome {
    /// the server answered
    Answered {
        /// the response
        response: FfiResponse,
        /// the SHA-256 of the body, 32 bytes, when the host hashed it as it arrived; the core
        /// hashes it otherwise
        sha256: Option<Bytes>,
    },
    /// the request got no answer
    Failed {
        /// the platform's reason
        reason: String,
    },
}

/// a call to the platform that got no answer
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Error)]
pub enum TransportError {
    /// the request or the socket failed
    Failed {
        /// the platform's reason
        reason: String,
    },
    /// the blob store or the state store failed
    Store {
        /// the platform's reason
        reason: String,
        /// the number the host keeps what its store threw under, or 0 for none
        failure: u64,
    },
    /// the store does not hold the stored body an `upload` or `hash` names
    Unavailable {
        /// the body's SHA-256
        hash: FileHash,
    },
}

impl Display for TransportError {
    fn fmt(&self, formatter: &mut Formatter<'_>) -> fmt::Result {
        match self {
            Self::Failed { reason } | Self::Store { reason, .. } => formatter.write_str(reason),
            Self::Unavailable { hash } => write!(formatter, "the store does not hold blob {hash}"),
        }
    }
}

impl std::error::Error for TransportError {}

impl From<uniffi::UnexpectedUniFFICallbackError> for TransportError {
    fn from(error: uniffi::UnexpectedUniFFICallbackError) -> Self {
        Self::Failed {
            reason: error.reason,
        }
    }
}

impl TransportError {
    /// the platform's reason
    pub(crate) fn reason(&self) -> String {
        self.to_string()
    }

    /// the number the host keeps what its store threw under, or 0 for none
    pub(crate) const fn failure(&self) -> u64 {
        match self {
            Self::Failed { .. } | Self::Unavailable { .. } => 0,
            Self::Store { failure, .. } => *failure,
        }
    }

    /// this as the failure of a body's `upload` or `hash`
    fn of_body(self) -> BodyFailure<Self> {
        match self {
            Self::Unavailable { hash } => BodyFailure::Unavailable(hash),
            other => BodyFailure::Platform(other),
        }
    }
}

/// the SHA-256, crc32c and length of a body
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiBodyHashes {
    /// the SHA-256
    pub sha256: FileHash,
    /// the crc32c (Castagnoli)
    pub crc32c: u32,
    /// the number of bytes
    pub size: u64,
}

impl From<FfiBodyHashes> for rmapi::platform::BodyHashes {
    fn from(hashes: FfiBodyHashes) -> Self {
        Self::new(hashes.sha256, hashes.crc32c, hashes.size)
    }
}

impl From<rmapi::platform::BodyHashes> for FfiBodyHashes {
    fn from(hashes: rmapi::platform::BodyHashes) -> Self {
        Self {
            sha256: hashes.sha256(),
            crc32c: hashes.crc32c(),
            size: hashes.size(),
        }
    }
}

/// a pdf or epub a caller hands in to upload
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiBody {
    /// a file, which the platform reads to hash and to send
    File {
        /// its path
        path: String,
        /// its hashes, when computed earlier
        hashes: Option<FfiBodyHashes>,
    },
    /// bytes in memory
    Bytes {
        /// the body
        bytes: Bytes,
        /// its hashes, when computed earlier
        hashes: Option<FfiBodyHashes>,
    },
    /// bytes the platform holds under their SHA-256, in its store or lent to it, which never
    /// cross into the core
    Held {
        /// their hashes
        hashes: FfiBodyHashes,
    },
}

/// a body for the platform to hash or send
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiBodySource {
    /// the blob the platform's store holds under this hash
    Stored {
        /// the SHA-256
        hash: FileHash,
    },
    /// a body the caller handed in
    Given {
        /// the body
        body: FfiBody,
    },
}

/// the result of a `download`
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiDownloaded {
    /// the body was stored under the SHA-256 of the bytes read
    Stored {
        /// their SHA-256
        sha256: FileHash,
        /// the number of bytes read
        size: u64,
    },
    /// the server answered outside 2xx and nothing was stored
    Refused {
        /// the response
        response: FfiResponse,
    },
}

/// one blob to store
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiBlob {
    /// its SHA-256
    pub hash: FileHash,
    /// the bytes
    pub bytes: Bytes,
}

/// a library's saved state: the last snapshot and the records after it
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiSavedState {
    /// the last snapshot, if one was stored
    pub snapshot: Option<Bytes>,
    /// the records added after it, in order
    pub records: Vec<Bytes>,
}

/// one message from a notification socket
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiFrame {
    /// a text message
    Text {
        /// the message
        text: String,
    },
    /// a binary message
    Binary {
        /// the message
        bytes: Bytes,
    },
    /// the socket closed in an orderly way
    Closed,
}

/// the result of opening a socket
#[derive(uniffi::Enum)]
pub enum FfiHandshake {
    /// the server upgraded the connection, and the socket is in the slot `connect` was given
    Open,
    /// the server answered the upgrade with an ordinary response
    Refused {
        /// the response
        response: FfiResponse,
    },
}

impl Debug for FfiHandshake {
    fn fmt(&self, formatter: &mut Formatter<'_>) -> fmt::Result {
        match self {
            Self::Open => formatter.write_str("Open"),
            Self::Refused { response } => formatter.debug_tuple("Refused").field(response).finish(),
        }
    }
}

/// an open notification socket
#[uniffi::export(foreign)]
#[async_trait::async_trait]
pub trait FfiSocket: Send + Sync {
    /// wait for the next message
    async fn receive(&self) -> Result<FfiFrame, TransportError>;

    /// start the closing handshake
    async fn hang_up(&self) -> Result<(), TransportError>;

    /// free what the socket holds, once for every socket
    ///
    /// # Errors
    /// Whatever the platform throws, which is ignored.
    fn release(&self) -> Result<(), TransportError>;
}

/// the platform's blob store
#[uniffi::export(foreign)]
#[async_trait::async_trait]
pub trait FfiStore: Send + Sync {
    /// whether each blob is held, in the order asked
    async fn has(&self, hashes: Vec<FileHash>) -> Result<Vec<bool>, TransportError>;

    /// the blob, if it is held
    async fn get(&self, hash: FileHash) -> Result<Option<Bytes>, TransportError>;

    /// store each blob under its hash, atomically
    async fn put(&self, blobs: Vec<FfiBlob>) -> Result<(), TransportError>;

    /// delete every blob `keep` does not name
    async fn retain(&self, keep: Vec<FileHash>) -> Result<(), TransportError>;
}

/// the store of a library's saved state
#[uniffi::export(foreign)]
#[async_trait::async_trait]
pub trait FfiStateStore: Send + Sync {
    /// add `records` after the ones held, in order
    async fn append(&self, records: Vec<Bytes>) -> Result<(), TransportError>;

    /// replace everything held with `snapshot` and no records
    async fn replace(&self, snapshot: Bytes) -> Result<(), TransportError>;

    /// the snapshot and the records after it
    async fn load(&self) -> Result<FfiSavedState, TransportError>;

    /// remove everything held
    async fn clear(&self) -> Result<(), TransportError>;
}

/// the bytes of a download that have arrived so far, which the platform reports as they do
#[derive(Debug, uniffi::Object)]
pub struct FfiReceived(Received);

#[uniffi::export]
impl FfiReceived {
    /// report that `bytes` of the body have arrived so far, from 0 again if it starts over
    pub fn report(&self, bytes: u64) {
        self.0.report(bytes);
    }
}

/// everything the core needs from its host
#[uniffi::export(foreign)]
#[async_trait::async_trait]
pub trait FfiPlatform: Send + Sync {
    /// make every request and answer each in order
    async fn send_many(&self, requests: Vec<FfiRequest>)
    -> Result<Vec<FfiOutcome>, TransportError>;

    /// send `source` as the body of `request`, failing with `Unavailable` if the store does
    /// not hold a stored source
    async fn upload(
        &self,
        request: FfiRequest,
        source: FfiBodySource,
    ) -> Result<FfiResponse, TransportError>;

    /// make the `GET` and store the body under its SHA-256, whole or not at all, reporting
    /// to `received` the bytes that have arrived as they do
    async fn download(
        &self,
        request: FfiRequest,
        received: Arc<FfiReceived>,
    ) -> Result<FfiDownloaded, TransportError>;

    /// compute the hashes of `source`, failing with `Unavailable` if the store does not hold
    /// a stored source
    async fn hash(&self, source: FfiBodySource) -> Result<FfiBodyHashes, TransportError>;

    /// store `body` under its SHA-256, whole or not at all, and return its hashes
    async fn keep(&self, body: FfiBody) -> Result<FfiBodyHashes, TransportError>;

    /// open a websocket with `request`, putting an open socket in `slot` before returning
    async fn connect(
        &self,
        request: FfiRequest,
        slot: Arc<FfiSocketSlot>,
    ) -> Result<FfiHandshake, TransportError>;

    /// finish after `millis`
    async fn sleep(&self, millis: u64);

    /// the blob store
    fn store(&self) -> Arc<dyn FfiStore>;

    /// the store of a library's saved state
    fn state(&self) -> Arc<dyn FfiStateStore>;

    /// the most requests in one `send_many` and blobs in one `has` or `put`
    fn max_batch(&self) -> u32;
}

const fn method_of(method: Method) -> FfiMethod {
    match method {
        Method::Get => FfiMethod::Get,
        Method::Put => FfiMethod::Put,
        _ => FfiMethod::Post,
    }
}

fn request_of(request: &Request) -> FfiRequest {
    FfiRequest {
        method: method_of(request.method),
        url: request.url.clone(),
        headers: request
            .headers
            .iter()
            .map(|(name, value)| FfiHeader {
                name: (*name).to_owned(),
                value: (**value).to_owned(),
            })
            .collect(),
        body: request.body.clone().map(Bytes),
        retryable: request.retryable,
        status_only: request.status_only,
    }
}

fn response_of(answer: FfiResponse) -> Response {
    Response::new(answer.status, answer.body.0)
}

/// the answer with the host's hash of its body, or the core's when the host gave none or not
/// 32 bytes
fn hashed_of(answer: FfiResponse, sha256: Option<Bytes>) -> HashedResponse {
    let digest = sha256.and_then(|bytes| <[u8; 32]>::try_from(&bytes.0[..]).ok());
    let response = response_of(answer);
    match digest {
        Some(digest) => HashedResponse::new(response, FileHash::from_bytes(digest)),
        None => HashedResponse::of(response),
    }
}

fn source_of(source: rmapi::platform::Body<'_, FfiBody>) -> FfiBodySource {
    match source {
        rmapi::platform::Body::Stored(hash) => FfiBodySource::Stored { hash },
        rmapi::platform::Body::Given(FfiBody::Held { hashes }) => FfiBodySource::Stored {
            hash: hashes.sha256,
        },
        rmapi::platform::Body::Given(body) => FfiBodySource::Given { body: body.clone() },
    }
}

/// what a slot holds
enum Slotted {
    /// nothing yet
    Waiting,
    /// the socket the host opened
    Filled(ForeignSocket),
    /// nothing: the core stopped waiting, and a socket put here is released at once
    Abandoned,
}

/// where the host puts the socket it opened
///
/// A socket returned from the host's `connect` would be lost, never released, if the core
/// stopped waiting between the host's return and the core's next look: the bindings drop a
/// result nobody waits for without freeing it. Handed over through a call of its own, the
/// socket is released by the core either way.
#[derive(uniffi::Object)]
pub struct FfiSocketSlot(Mutex<Slotted>);

impl Debug for FfiSocketSlot {
    fn fmt(&self, formatter: &mut Formatter<'_>) -> fmt::Result {
        formatter.write_str("FfiSocketSlot")
    }
}

impl FfiSocketSlot {
    /// an empty slot
    fn new() -> Arc<Self> {
        Arc::new(Self(Mutex::new(Slotted::Waiting)))
    }

    /// what the slot holds, leaving `then` in its place
    fn replace(&self, then: Slotted) -> Slotted {
        let mut slotted = self.0.lock().unwrap_or_else(PoisonError::into_inner);
        std::mem::replace(&mut *slotted, then)
    }
}

#[uniffi::export]
impl FfiSocketSlot {
    /// hand over `socket`, which is released at once if the core no longer waits for it
    pub fn fill(&self, socket: Arc<dyn FfiSocket>) {
        let socket = ForeignSocket(socket);
        let mut slotted = self.0.lock().unwrap_or_else(PoisonError::into_inner);
        if matches!(*slotted, Slotted::Waiting) {
            *slotted = Slotted::Filled(socket);
        } else {
            drop(slotted);
            drop(socket);
        }
    }
}

/// marks a slot abandoned when the core stops waiting, releasing a socket left in it
struct Abandon(Arc<FfiSocketSlot>);

impl Drop for Abandon {
    fn drop(&mut self) {
        drop(self.0.replace(Slotted::Abandoned));
    }
}

/// the foreign socket as the core's
pub(crate) struct ForeignSocket(Arc<dyn FfiSocket>);

impl Debug for ForeignSocket {
    fn fmt(&self, formatter: &mut Formatter<'_>) -> fmt::Result {
        formatter.write_str("ForeignSocket")
    }
}

impl rmapi::platform::Socket for ForeignSocket {
    type Error = TransportError;

    async fn receive(&mut self) -> Result<rmapi::platform::Frame, TransportError> {
        Ok(match self.0.receive().await? {
            FfiFrame::Text { text } => rmapi::platform::Frame::Text(text),
            FfiFrame::Binary { bytes } => rmapi::platform::Frame::Binary(bytes.0),
            FfiFrame::Closed => rmapi::platform::Frame::Closed,
        })
    }

    async fn close(&mut self) {
        let _ = self.0.hang_up().await;
    }
}

impl Drop for ForeignSocket {
    fn drop(&mut self) {
        let _ = self.0.release();
    }
}

/// the foreign blob store as the core's
#[derive(Clone)]
pub(crate) struct ForeignStore(Arc<dyn FfiStore>);

impl Debug for ForeignStore {
    fn fmt(&self, formatter: &mut Formatter<'_>) -> fmt::Result {
        formatter.write_str("ForeignStore")
    }
}

impl rmapi::platform::Store for ForeignStore {
    type Error = TransportError;

    async fn has(&self, hashes: &[FileHash]) -> Result<Vec<bool>, TransportError> {
        self.0.has(hashes.to_vec()).await
    }

    async fn get(&self, hash: FileHash) -> Result<Option<rmapi::Bytes>, TransportError> {
        Ok(self.0.get(hash).await?.map(|bytes| bytes.0))
    }

    async fn put(&self, blobs: &[rmapi::platform::Blob]) -> Result<(), TransportError> {
        self.0
            .put(
                blobs
                    .iter()
                    .map(|blob| FfiBlob {
                        hash: blob.hash(),
                        bytes: Bytes(blob.bytes().clone()),
                    })
                    .collect(),
            )
            .await
    }

    async fn retain(&self, keep: &HashSet<FileHash>) -> Result<(), TransportError> {
        let mut named: Vec<FileHash> = keep.iter().copied().collect();
        named.sort_unstable_by_key(|hash| *hash.as_bytes());
        self.0.retain(named).await
    }
}

/// the foreign state store as the core's
#[derive(Clone)]
pub(crate) struct ForeignState(Arc<dyn FfiStateStore>);

impl Debug for ForeignState {
    fn fmt(&self, formatter: &mut Formatter<'_>) -> fmt::Result {
        formatter.write_str("ForeignState")
    }
}

impl rmapi::platform::StateStore for ForeignState {
    type Error = TransportError;

    async fn append(&self, records: &[rmapi::Bytes]) -> Result<(), TransportError> {
        self.0
            .append(records.iter().cloned().map(Bytes).collect())
            .await
    }

    async fn replace(&self, snapshot: rmapi::Bytes) -> Result<(), TransportError> {
        self.0.replace(Bytes(snapshot)).await
    }

    async fn load(&self) -> Result<rmapi::platform::SavedState, TransportError> {
        let saved = self.0.load().await?;
        Ok(rmapi::platform::SavedState::new(
            saved.snapshot.map(|bytes| bytes.0),
            saved.records.into_iter().map(|bytes| bytes.0).collect(),
        ))
    }

    async fn clear(&self) -> Result<(), TransportError> {
        self.0.clear().await
    }
}

/// the foreign platform as the core's, with Rust's own randomness
#[derive(Clone)]
pub(crate) struct ForeignPlatform {
    foreign: Arc<dyn FfiPlatform>,
    store: ForeignStore,
    state: ForeignState,
    max_batch: NonZeroUsize,
}

impl Debug for ForeignPlatform {
    fn fmt(&self, formatter: &mut Formatter<'_>) -> fmt::Result {
        formatter.write_str("ForeignPlatform")
    }
}

impl ForeignPlatform {
    pub(crate) fn new(foreign: Arc<dyn FfiPlatform>) -> Self {
        let max_batch = NonZeroUsize::new(usize::try_from(foreign.max_batch()).unwrap_or(1))
            .unwrap_or(rmapi::platform::DEFAULT_MAX_BATCH);
        Self {
            store: ForeignStore(foreign.store()),
            state: ForeignState(foreign.state()),
            foreign,
            max_batch,
        }
    }
}

impl rmapi::platform::Platform for ForeignPlatform {
    type Error = TransportError;
    type Body = FfiBody;
    type Socket = ForeignSocket;
    type Store = ForeignStore;
    type State = ForeignState;

    async fn send_many(&self, requests: &[Request]) -> Vec<Result<HashedResponse, TransportError>> {
        match self
            .foreign
            .send_many(requests.iter().map(request_of).collect())
            .await
        {
            Ok(outcomes) => outcomes
                .into_iter()
                .map(|outcome| match outcome {
                    FfiOutcome::Answered { response, sha256 } => Ok(hashed_of(response, sha256)),
                    FfiOutcome::Failed { reason } => Err(TransportError::Failed { reason }),
                })
                .collect(),
            Err(error) => requests.iter().map(|_| Err(error.clone())).collect(),
        }
    }

    async fn upload(
        &self,
        request: &Request,
        body: rmapi::platform::Body<'_, FfiBody>,
    ) -> Result<Response, BodyFailure<TransportError>> {
        let answer = self
            .foreign
            .upload(request_of(request), source_of(body))
            .await
            .map_err(TransportError::of_body)?;
        Ok(response_of(answer))
    }

    async fn download(
        &self,
        request: &Request,
        received: &Received,
    ) -> Result<rmapi::platform::Downloaded, TransportError> {
        let received = Arc::new(FfiReceived(received.clone()));
        Ok(
            match self.foreign.download(request_of(request), received).await? {
                FfiDownloaded::Stored { sha256, size } => {
                    rmapi::platform::Downloaded::Stored { sha256, size }
                }
                FfiDownloaded::Refused { response } => {
                    rmapi::platform::Downloaded::Refused(response_of(response))
                }
            },
        )
    }

    async fn hash(
        &self,
        body: rmapi::platform::Body<'_, FfiBody>,
    ) -> Result<rmapi::platform::BodyHashes, BodyFailure<TransportError>> {
        match body {
            rmapi::platform::Body::Given(
                FfiBody::File {
                    hashes: Some(known),
                    ..
                }
                | FfiBody::Bytes {
                    hashes: Some(known),
                    ..
                }
                | FfiBody::Held { hashes: known },
            ) => Ok((*known).into()),
            rmapi::platform::Body::Given(FfiBody::Bytes { bytes, .. }) => {
                Ok(rmapi::platform::BodyHashes::of(&bytes.0))
            }
            _ => Ok(self
                .foreign
                .hash(source_of(body))
                .await
                .map_err(TransportError::of_body)?
                .into()),
        }
    }

    async fn keep(&self, body: &FfiBody) -> Result<rmapi::platform::BodyHashes, TransportError> {
        match body {
            FfiBody::Held { hashes } => Ok((*hashes).into()),
            FfiBody::File { .. } | FfiBody::Bytes { .. } => {
                Ok(self.foreign.keep(body.clone()).await?.into())
            }
        }
    }

    async fn connect(
        &self,
        request: &Request,
    ) -> Result<rmapi::platform::Handshake<ForeignSocket>, TransportError> {
        let slot = FfiSocketSlot::new();
        let _abandon = Abandon(Arc::clone(&slot));
        Ok(
            match self
                .foreign
                .connect(request_of(request), Arc::clone(&slot))
                .await?
            {
                FfiHandshake::Open => match slot.replace(Slotted::Abandoned) {
                    Slotted::Filled(socket) => rmapi::platform::Handshake::Open(socket),
                    Slotted::Waiting | Slotted::Abandoned => {
                        return Err(TransportError::Failed {
                            reason: "the platform opened a socket but handed over none".to_owned(),
                        });
                    }
                },
                FfiHandshake::Refused { response } => {
                    rmapi::platform::Handshake::Refused(response_of(response))
                }
            },
        )
    }

    fn store(&self) -> &ForeignStore {
        &self.store
    }

    fn state(&self) -> &ForeignState {
        &self.state
    }

    fn max_batch(&self) -> NonZeroUsize {
        self.max_batch
    }

    async fn sleep(&self, duration: Duration) {
        let millis = u64::try_from(duration.as_millis()).unwrap_or(u64::MAX);
        self.foreign.sleep(millis).await;
    }
}

#[cfg(test)]
mod tests {
    use super::{Abandon, FfiFrame, FfiSocket, FfiSocketSlot, ForeignSocket, TransportError};
    use std::sync::Arc;
    use std::sync::atomic::{AtomicU64, Ordering};

    /// a socket that counts each release, and fails each time
    struct Counted(AtomicU64);

    #[async_trait::async_trait]
    impl FfiSocket for Counted {
        async fn receive(&self) -> Result<FfiFrame, TransportError> {
            Ok(FfiFrame::Closed)
        }

        async fn hang_up(&self) -> Result<(), TransportError> {
            Ok(())
        }

        fn release(&self) -> Result<(), TransportError> {
            self.0.fetch_add(1, Ordering::Relaxed);
            Err(TransportError::Failed {
                reason: "already gone".to_owned(),
            })
        }
    }

    #[test]
    fn a_socket_handed_over_after_the_core_stopped_waiting_is_released() {
        let socket = Arc::new(Counted(AtomicU64::new(0)));
        let slot = FfiSocketSlot::new();
        drop(Abandon(Arc::clone(&slot)));
        slot.fill(Arc::<Counted>::clone(&socket));
        assert_eq!(socket.0.load(Ordering::Relaxed), 1);
    }

    #[test]
    fn a_socket_left_in_the_slot_is_released_when_the_core_stops_waiting() {
        let socket = Arc::new(Counted(AtomicU64::new(0)));
        let slot = FfiSocketSlot::new();
        let abandon = Abandon(Arc::clone(&slot));
        slot.fill(Arc::<Counted>::clone(&socket));
        assert_eq!(socket.0.load(Ordering::Relaxed), 0);
        drop(abandon);
        assert_eq!(socket.0.load(Ordering::Relaxed), 1);
    }

    #[test]
    fn a_socket_the_core_drops_is_released_once() {
        let socket = Arc::new(Counted(AtomicU64::new(0)));
        drop(ForeignSocket(Arc::<Counted>::clone(&socket)));
        assert_eq!(socket.0.load(Ordering::Relaxed), 1);
    }
}
