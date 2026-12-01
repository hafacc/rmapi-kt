//! the in-memory reMarkable cloud of [`rmapi::testing`], exported through uniffi for
//! rmapi-kt-testing
//!
//! A request crosses as the method, url, headers and body the platform would have sent, and
//! the answer as its status and body, so the cloud stands in for the network under any
//! http client. An answer takes one call of numbers alone: the request and the answer are
//! packed into the buffers of a [lane](cloud_lane_new), which the platform copies in and out
//! of by address, since a call that carries bytes costs several calls more than the answer.
//! These exports are rmapi-kt-testing's internals: its public classes wrap
//! them. They are a library of their own, apart from rmapi-ffi's: the two share no Rust
//! state, since a client reaches the cloud only through its platform's requests and sockets.

#![forbid(unsafe_code)]
#![expect(
    clippy::needless_pass_by_value,
    reason = "uniffi hands every argument over owned"
)]

use rmapi::platform::{Frame, Handshake, Method, Request, Response, Socket as _};
use rmapi::testing::{self, CloudError, CloudOptions, NotebookPage, Unreachable};
use rmapi::{FileHash, ItemKind, PageId, Parent};
use std::collections::{BTreeMap, BTreeSet};
use std::future::Future as _;
use std::pin::pin;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::task::{Context, Waker};

/// why the cloud did not do as asked
#[derive(Debug, Clone, uniffi::Error)]
pub enum FfiCloudError {
    /// the request failed at the transport, as the failure switches make some
    Unreachable {
        /// what failed
        description: String,
    },
    /// the account has no such item, or cannot read an index the change reads
    Unchanged {
        /// what was missing
        description: String,
    },
    /// an argument is not what it names: a parent, a page id, a hash or a method
    Invalid {
        /// what was wrong
        description: String,
    },
}

impl std::fmt::Display for FfiCloudError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Unreachable { description }
            | Self::Unchanged { description }
            | Self::Invalid { description } => formatter.write_str(description),
        }
    }
}

impl std::error::Error for FfiCloudError {}

impl From<Unreachable> for FfiCloudError {
    fn from(unreachable: Unreachable) -> Self {
        Self::Unreachable {
            description: unreachable.to_string(),
        }
    }
}

impl From<CloudError> for FfiCloudError {
    fn from(error: CloudError) -> Self {
        Self::Unchanged {
            description: error.to_string(),
        }
    }
}

/// an argument that is not what it names, for `description`
fn invalid(description: impl std::fmt::Display) -> FfiCloudError {
    FfiCloudError::Invalid {
        description: description.to_string(),
    }
}

/// `mutex`'s guard, whether or not a holder panicked
fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// an http method the cloud answers
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiCloudMethod {
    /// a read
    Get,
    /// a blob or root write
    Put,
    /// registration, a session and ingestion
    Post,
}

impl From<FfiCloudMethod> for Method {
    fn from(method: FfiCloudMethod) -> Self {
        match method {
            FfiCloudMethod::Get => Self::Get,
            FfiCloudMethod::Put => Self::Put,
            FfiCloudMethod::Post => Self::Post,
        }
    }
}

/// the cloud's name for `method`, which is one of the three it answers
const fn method_of(method: Method) -> FfiCloudMethod {
    match method {
        Method::Get => FfiCloudMethod::Get,
        Method::Put => FfiCloudMethod::Put,
        _ => FfiCloudMethod::Post,
    }
}

/// one header of a request
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiCloudHeader {
    /// the header's name
    pub name: String,
    /// its value
    pub value: String,
}

/// a request as the platform sends it
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiCloudRequest {
    /// the method
    pub method: FfiCloudMethod,
    /// the full url
    pub url: String,
    /// the headers, in order
    pub headers: Vec<FfiCloudHeader>,
    /// the body, if any
    pub body: Option<Vec<u8>>,
}

/// the cloud's answer to a request
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiCloudResponse {
    /// the http status
    pub status: u16,
    /// the body
    pub body: Vec<u8>,
}

impl From<Response> for FfiCloudResponse {
    fn from(response: Response) -> Self {
        Self {
            status: response.status,
            body: response.body.to_vec(),
        }
    }
}

/// every header name a request has carried in, each kept for good, since the core's requests
/// name headers by `&'static str`; the platform sends only a handful
static HEADER_NAMES: Mutex<BTreeSet<&'static str>> = Mutex::new(BTreeSet::new());

/// `name` as a name that lives for good, kept once
fn header_name(name: &str) -> &'static str {
    let mut names = lock(&HEADER_NAMES);
    if let Some(&held) = names.get(name) {
        held
    } else {
        let kept: &'static str = Box::leak(name.to_owned().into_boxed_str());
        names.insert(kept);
        kept
    }
}

impl From<FfiCloudRequest> for Request {
    fn from(request: FfiCloudRequest) -> Self {
        let headers = request
            .headers
            .into_iter()
            .map(|header| (header_name(&header.name), Arc::from(header.value)))
            .collect();
        Self::new(
            request.method.into(),
            request.url,
            headers,
            request.body.map(rmapi::Bytes::from),
        )
    }
}

/// pairs of a name and a value as headers
fn headers_of(pairs: &[(String, String)]) -> Vec<FfiCloudHeader> {
    pairs
        .iter()
        .map(|(name, value)| FfiCloudHeader {
            name: name.clone(),
            value: value.clone(),
        })
        .collect()
}

/// how a cloud is made where nothing else is said
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiCloudDefaults {
    /// the device its device token names
    pub device_id: String,
    /// the account every token it issues names
    pub account_id: String,
    /// whether it logs requests and refuses what the account refuses
    pub checks: bool,
}

/// how a cloud is made where nothing else is said
#[uniffi::export]
#[must_use]
pub fn cloud_defaults() -> FfiCloudDefaults {
    let defaults = CloudOptions::default();
    FfiCloudDefaults {
        device_id: defaults.device_id.to_owned(),
        account_id: defaults.account_id.to_owned(),
        checks: defaults.checks,
    }
}

/// the hosts the cloud answers at
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiCloudHosts {
    /// the auth host
    pub auth_host: String,
    /// the storage host
    pub raw_host: String,
    /// the ingestion host
    pub upload_host: String,
}

/// the hosts the cloud answers at
#[uniffi::export]
#[must_use]
pub fn cloud_hosts() -> FfiCloudHosts {
    FfiCloudHosts {
        auth_host: testing::AUTH_HOST.to_owned(),
        raw_host: testing::RAW_HOST.to_owned(),
        upload_host: testing::UPLOAD_HOST.to_owned(),
    }
}

/// a device token, an unsigned jwt naming `device` and `account`
#[uniffi::export]
#[must_use]
pub fn cloud_device_token(device: String, account: String) -> String {
    testing::device_token(&device, &account)
}

/// a session token, an unsigned jwt naming `device`
#[uniffi::export]
#[must_use]
pub fn cloud_session_token(device: String) -> String {
    testing::session_token(&device)
}

/// the `x-goog-hash` header a blob write of `bytes` carries
#[uniffi::export]
#[must_use]
pub fn cloud_checksum_header(bytes: Vec<u8>) -> String {
    testing::checksum_header(&bytes)
}

/// when every seeded item was made and last changed, in epoch milliseconds
#[uniffi::export]
#[must_use]
pub const fn cloud_seeded_at() -> u64 {
    testing::SEEDED_AT
}

/// the kind of an item, as its `.metadata` says
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiCloudKind {
    /// a document
    Document,
    /// a folder
    Folder,
    /// a template
    Template,
}

/// one item of the account, as its root index and `.metadata` say
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiCloudItem {
    /// the name the root index lists it under, its id
    pub id: String,
    /// the hash of its index
    pub hash: String,
    /// its `visibleName`, empty if its `.metadata` is missing or unreadable
    pub name: String,
    /// its kind, or none if its `.metadata` is missing, unreadable or of a kind not known
    pub kind: Option<FfiCloudKind>,
    /// its parent's text, or none if its `.metadata` is missing or unreadable
    pub parent: Option<String>,
    /// whether its `.metadata` says it is deleted
    pub deleted: bool,
}

impl From<testing::CloudItem> for FfiCloudItem {
    fn from(item: testing::CloudItem) -> Self {
        Self {
            hash: item.hash.to_string(),
            kind: item.kind.and_then(|kind| match kind {
                ItemKind::Document => Some(FfiCloudKind::Document),
                ItemKind::Folder => Some(FfiCloudKind::Folder),
                ItemKind::Template => Some(FfiCloudKind::Template),
                _ => None,
            }),
            parent: item.parent.map(|parent| parent.to_string()),
            deleted: item.deleted,
            name: item.name,
            id: item.id,
        }
    }
}

/// how many requests of each kind the cloud was sent, whatever it answered
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiTraffic {
    /// every request
    pub requests: u64,
    /// reads of the root pointer
    pub root_reads: u64,
    /// writes of the root pointer
    pub root_writes: u64,
    /// reads of a blob
    pub blob_reads: u64,
    /// writes of a blob
    pub blob_writes: u64,
    /// bytes of blob bodies answered
    pub blob_bytes_read: u64,
    /// session tokens asked for, refused or not
    pub session_fetches: u64,
    /// uploads to the ingestion endpoint
    pub ingests: u64,
    /// notification sockets opened
    pub sockets_opened: u64,
}

impl From<testing::Traffic> for FfiTraffic {
    fn from(traffic: testing::Traffic) -> Self {
        Self {
            requests: traffic.requests,
            root_reads: traffic.root_reads,
            root_writes: traffic.root_writes,
            blob_reads: traffic.blob_reads,
            blob_writes: traffic.blob_writes,
            blob_bytes_read: traffic.blob_bytes_read,
            session_fetches: traffic.session_fetches,
            ingests: traffic.ingests,
            sockets_opened: traffic.sockets_opened,
        }
    }
}

/// one request the cloud was sent, as it arrived
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiLoggedRequest {
    /// the method
    pub method: FfiCloudMethod,
    /// the full url
    pub url: String,
    /// the headers, in order
    pub headers: Vec<FfiCloudHeader>,
    /// the body, empty for none
    pub body: Vec<u8>,
    /// the status answered, or none for a request that failed at the transport
    pub status: Option<u16>,
}

impl From<testing::LoggedRequest> for FfiLoggedRequest {
    fn from(logged: testing::LoggedRequest) -> Self {
        Self {
            method: method_of(logged.method),
            headers: headers_of(&logged.headers),
            body: logged.body.to_vec(),
            status: logged.status,
            url: logged.url,
        }
    }
}

/// the parent `text` names: empty for the root, `trash`, or a folder's id
fn parent_of(text: &str) -> Result<Parent, FfiCloudError> {
    Parent::parse(text).map_err(invalid)
}

/// the blob hash `text` names
fn hash_of(text: &str) -> Result<FileHash, FfiCloudError> {
    FileHash::parse(text).map_err(invalid)
}

/// an in-memory reMarkable account, and the number [`cloud_lane_answer`] knows it by
#[derive(Debug, uniffi::Object)]
pub struct FfiFakeCloud(testing::FakeCloud, u64);

/// every cloud [`cloud_lane_answer`] can answer for, by number
static CLOUDS: Mutex<BTreeMap<u64, testing::FakeCloud>> = Mutex::new(BTreeMap::new());

/// the number the next cloud is known by
static NEXT_CLOUD: AtomicU64 = AtomicU64::new(1);

impl Drop for FfiFakeCloud {
    fn drop(&mut self) {
        lock(&CLOUDS).remove(&self.1);
    }
}

#[uniffi::export]
impl FfiFakeCloud {
    /// an empty account whose tokens name `device_id` and `account_id`, checking what the
    /// account checks if `checks`
    #[uniffi::constructor]
    #[must_use]
    pub fn new(device_id: String, account_id: String, checks: bool) -> Self {
        let cloud = testing::FakeCloud::new(&CloudOptions {
            device_id: &device_id,
            account_id: &account_id,
            checks,
        });
        let number = NEXT_CLOUD.fetch_add(1, Ordering::Relaxed);
        lock(&CLOUDS).insert(number, cloud.clone());
        Self(cloud, number)
    }

    /// the number [`cloud_lane_answer`] knows this cloud by, while it lives
    #[must_use]
    pub const fn number(&self) -> u64 {
        self.1
    }

    /// the device this cloud's device token names
    #[must_use]
    pub fn device_id(&self) -> String {
        self.0.device_id().to_owned()
    }

    /// the account every token this cloud issues names
    #[must_use]
    pub fn account_id(&self) -> String {
        self.0.account_id().to_owned()
    }

    /// the token of the device `device_id`, as registering returns it
    #[must_use]
    pub fn device_token(&self) -> String {
        self.0.device_token().to_owned()
    }

    /// a new item id, minted in order
    #[must_use]
    pub fn new_item_id(&self) -> String {
        self.0.new_item_id().to_string()
    }

    /// a new page id, minted in order
    #[must_use]
    pub fn new_page_id(&self) -> String {
        self.0.new_page_id().to_string()
    }

    /// items to add as another device would, written in one root write by `put`
    #[must_use]
    pub fn seeding(&self) -> Arc<FfiSeeding> {
        Arc::new(FfiSeeding(Mutex::new(self.0.seeding())))
    }

    /// the hash of the root index
    #[must_use]
    pub fn root_hash(&self) -> String {
        self.0.root_hash().to_string()
    }

    /// the account's generation, which each move of the root raises
    #[must_use]
    pub fn generation(&self) -> u64 {
        self.0.generation()
    }

    /// every item the root index lists, in the order of their ids
    #[must_use]
    pub fn items(&self) -> Vec<FfiCloudItem> {
        self.0.items().into_iter().map(FfiCloudItem::from).collect()
    }

    /// the item listed as `id`, if the account has one
    #[must_use]
    pub fn item(&self, id: String) -> Option<FfiCloudItem> {
        self.0.item(&id).map(FfiCloudItem::from)
    }

    /// the names of the item `id`'s files, as its index lists them
    #[must_use]
    pub fn file_names(&self, id: String) -> Vec<String> {
        self.0.file_names(&id)
    }

    /// the item `id`'s file named `name` in full, if it has one
    #[must_use]
    pub fn file(&self, id: String, name: String) -> Option<Vec<u8>> {
        self.0.file(&id, &name)
    }

    /// the blob stored under `hash`, if the account has it
    ///
    /// # Errors
    /// [`FfiCloudError::Invalid`] if `hash` is not a hash.
    pub fn blob(&self, hash: String) -> Result<Option<Vec<u8>>, FfiCloudError> {
        Ok(self.0.blob(hash_of(&hash)?))
    }

    /// whether every blob the account's indexes name is stored
    #[must_use]
    pub fn is_whole(&self) -> bool {
        self.0.is_whole()
    }

    /// write the item `id`'s file `name` as another device would, giving the hash of its new
    /// index
    ///
    /// # Errors
    /// [`FfiCloudError::Unchanged`] if the account has no item `id` or cannot read its index.
    pub fn write_file(
        &self,
        id: String,
        name: String,
        bytes: Vec<u8>,
    ) -> Result<String, FfiCloudError> {
        Ok(self.0.write_file(&id, &name, &bytes)?.to_string())
    }

    /// drop the item `id`'s file `name`, giving the hash of its new index
    ///
    /// # Errors
    /// [`FfiCloudError::Unchanged`] if the account has no item `id` or cannot read its index.
    pub fn remove_file(&self, id: String, name: String) -> Result<String, FfiCloudError> {
        Ok(self.0.remove_file(&id, &name)?.to_string())
    }

    /// remove the item `id` from the root index, as a purge by another device does
    pub fn remove_item(&self, id: String) {
        self.0.remove_item(&id);
    }

    /// the item `id`'s `.metadata` to edit and put back, if it has a readable one
    #[must_use]
    pub fn metadata_edit(&self, id: String) -> Option<Arc<FfiMetadataEdit>> {
        self.0
            .metadata_edit(&id)
            .map(|edit| Arc::new(FfiMetadataEdit(Mutex::new(edit))))
    }

    /// forget every blob larger than `bytes`
    pub fn forget_blobs_over(&self, bytes: u64) {
        self.0.forget_blobs_over(bytes);
    }

    /// how many requests of each kind the cloud was sent
    #[must_use]
    pub fn traffic(&self) -> FfiTraffic {
        self.0.traffic().into()
    }

    /// every request the cloud was sent, in order, kept only with checks on
    #[must_use]
    pub fn requests(&self) -> Vec<FfiLoggedRequest> {
        self.0
            .requests()
            .into_iter()
            .map(FfiLoggedRequest::from)
            .collect()
    }

    /// forget the requests sent and their counts
    pub fn reset_traffic(&self) {
        self.0.reset_traffic();
    }

    /// make the next `count` root writes lose, as though another device wrote first
    pub fn steal_races(&self, count: u64) {
        self.0.steal_races(count);
    }

    /// fail the next `count` requests at the transport before acting on them
    pub fn drop_requests(&self, count: u64) {
        self.0.drop_requests(count);
    }

    /// act on the next `count` requests and then fail each at the transport
    pub fn lose_answers(&self, count: u64) {
        self.0.lose_answers(count);
    }

    /// fail every request and every socket at the transport, or stop
    pub fn set_offline(&self, offline: bool) {
        self.0.set_offline(offline);
    }

    /// answer the next `count` requests with a 503, doing nothing
    pub fn server_errors(&self, count: u64) {
        self.0.server_errors(count);
    }

    /// answer the next `count` requests other than a token's with a 401
    pub fn refuse_sessions(&self, count: u64) {
        self.0.refuse_sessions(count);
    }

    /// answer every request that carries the session token `token` with a 401
    pub fn expire_session(&self, token: String) {
        self.0.expire_session(&token);
    }

    /// answer every request that carries a session token issued so far with a 401
    pub fn expire_all_sessions(&self) {
        self.0.expire_all_sessions();
    }

    /// answer every session fetch with a 401, as for a device token that was revoked
    pub fn revoke_device(&self) {
        self.0.revoke_device();
    }

    /// answer the next `count` session fetches with a 503
    pub fn busy_auth(&self, count: u64) {
        self.0.busy_auth(count);
    }

    /// answer the next `count` root reads with the root before the latest move
    pub fn serve_stale_roots(&self, count: u64) {
        self.0.serve_stale_roots(count);
    }

    /// answer the next `count` blob reads with only the first half of the blob
    pub fn truncate_reads(&self, count: u64) {
        self.0.truncate_reads(count);
    }

    /// answer every read of the blob `hash` with a 503
    ///
    /// # Errors
    /// [`FfiCloudError::Invalid`] if `hash` is not a hash.
    pub fn refuse_reads_of(&self, hash: String) -> Result<(), FfiCloudError> {
        self.0.refuse_reads_of(hash_of(&hash)?);
        Ok(())
    }

    /// answer the reads of the blob `hash` again
    ///
    /// # Errors
    /// [`FfiCloudError::Invalid`] if `hash` is not a hash.
    pub fn allow_reads_of(&self, hash: String) -> Result<(), FfiCloudError> {
        self.0.allow_reads_of(hash_of(&hash)?);
        Ok(())
    }

    /// answer the next request with `status` and `body`, doing nothing; queued in order
    pub fn answer_next(&self, status: u16, body: Vec<u8>) {
        self.0.answer_next(status, &body);
    }

    /// whether a root write that asks to tell other devices sends a sync event
    pub fn set_notify_on_root_write(&self, notify: bool) {
        self.0.set_notify_on_root_write(notify);
    }

    /// how many notification sockets are open
    #[must_use]
    pub fn open_sockets(&self) -> u64 {
        self.0.open_sockets()
    }

    /// the headers of every notification socket handshake, in order
    #[must_use]
    pub fn handshakes(&self) -> Vec<Vec<FfiCloudHeader>> {
        self.0
            .handshakes()
            .iter()
            .map(|pairs| headers_of(pairs))
            .collect()
    }

    /// tell every open notification socket that `device` sent `event`
    pub fn announce(&self, device: String, event: String) {
        self.0.announce(&device, &event);
    }

    /// close every open notification socket from the account's side
    pub fn hang_up(&self) {
        self.0.hang_up();
    }

    /// open a notification socket, or give the response that refused it
    ///
    /// # Errors
    /// [`FfiCloudError::Unreachable`] while the cloud is offline.
    pub fn connect(&self, request: FfiCloudRequest) -> Result<FfiCloudHandshake, FfiCloudError> {
        match self.0.connect(&request.into())? {
            Handshake::Open(socket) => Ok(FfiCloudHandshake::Open {
                socket: Arc::new(FfiCloudSocket(Mutex::new(socket))),
            }),
            Handshake::Refused(response) => Ok(FfiCloudHandshake::Refused {
                response: response.into(),
            }),
            _ => Err(invalid("the cloud answered a socket neither way")),
        }
    }
}

/// what opening a notification socket came to
#[derive(Debug, uniffi::Enum)]
pub enum FfiCloudHandshake {
    /// the socket opened
    Open {
        /// the socket
        socket: Arc<FfiCloudSocket>,
    },
    /// the cloud refused it with an ordinary response
    Refused {
        /// the response
        response: FfiCloudResponse,
    },
}

/// one message from a notification socket
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiCloudFrame {
    /// a text message
    Text {
        /// the message
        text: String,
    },
    /// a binary message
    Binary {
        /// the message
        bytes: Vec<u8>,
    },
    /// the socket closed
    Closed,
}

/// one notification socket the cloud opened
#[derive(Debug, uniffi::Object)]
pub struct FfiCloudSocket(Mutex<testing::CloudSocket>);

#[uniffi::export]
impl FfiCloudSocket {
    /// the next message, or `Closed` once the socket has closed
    pub async fn receive(&self) -> FfiCloudFrame {
        // The socket's receive keeps nothing between polls, so each poll asks a fresh one and
        // the lock is never held across a wait, leaving `hang_up` free to end it.
        let frame = std::future::poll_fn(|context| {
            let mut socket = lock(&self.0);
            pin!(socket.receive()).poll(context)
        })
        .await;
        match frame {
            Ok(Frame::Text(text)) => FfiCloudFrame::Text { text },
            Ok(Frame::Binary(bytes)) => FfiCloudFrame::Binary {
                bytes: bytes.to_vec(),
            },
            _ => FfiCloudFrame::Closed,
        }
    }

    /// close the socket from the client's side, ending a `receive` that is waiting
    pub fn hang_up(&self) {
        let mut socket = lock(&self.0);
        // closing awaits nothing, so one poll finishes it
        let _ = pin!(socket.close()).poll(&mut Context::from_waker(Waker::noop()));
    }
}

/// items to add as another device would, written in one root write by `put`
#[derive(Debug, uniffi::Object)]
pub struct FfiSeeding(Mutex<testing::Seeding>);

/// a seeded notebook page's id and `.rm` file
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiNotebookPage {
    /// the page's id
    pub id: String,
    /// its `.rm` file, or none for a page never drawn on
    pub rm: Option<Vec<u8>>,
}

/// one file of a seeded item, named in full
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiSeededFile {
    /// the name, such as `<id>.metadata` or `<id>/<page>.rm`
    pub name: String,
    /// the bytes
    pub bytes: Vec<u8>,
}

#[uniffi::export]
impl FfiSeeding {
    /// add a folder named `name` under `parent`
    ///
    /// # Errors
    /// [`FfiCloudError::Invalid`] if `parent` is not a parent.
    pub fn folder(&self, id: String, name: String, parent: String) -> Result<(), FfiCloudError> {
        lock(&self.0).folder(&id, &name, parent_of(&parent)?);
        Ok(())
    }

    /// add a pdf named `name` under `parent` with `body` as its file
    ///
    /// # Errors
    /// [`FfiCloudError::Invalid`] if `parent` is not a parent.
    pub fn pdf(
        &self,
        id: String,
        name: String,
        parent: String,
        body: Vec<u8>,
    ) -> Result<(), FfiCloudError> {
        lock(&self.0).pdf(&id, &name, parent_of(&parent)?, &body);
        Ok(())
    }

    /// add an epub named `name` under `parent` with `body` as its file
    ///
    /// # Errors
    /// [`FfiCloudError::Invalid`] if `parent` is not a parent.
    pub fn epub(
        &self,
        id: String,
        name: String,
        parent: String,
        body: Vec<u8>,
    ) -> Result<(), FfiCloudError> {
        lock(&self.0).epub(&id, &name, parent_of(&parent)?, &body);
        Ok(())
    }

    /// add a notebook named `name` under `parent` of `pages`, in order
    ///
    /// # Errors
    /// [`FfiCloudError::Invalid`] if `parent` is not a parent or a page's id is not one.
    pub fn notebook(
        &self,
        id: String,
        name: String,
        parent: String,
        pages: Vec<FfiNotebookPage>,
    ) -> Result<(), FfiCloudError> {
        let parent = parent_of(&parent)?;
        let ids = pages
            .iter()
            .map(|page| PageId::parse(&page.id).map_err(invalid))
            .collect::<Result<Vec<_>, _>>()?;
        let listed: Vec<NotebookPage<'_>> = ids
            .into_iter()
            .zip(&pages)
            .map(|(page, read)| NotebookPage {
                id: page,
                rm: read.rm.as_deref(),
            })
            .collect();
        lock(&self.0).notebook(&id, &name, parent, &listed);
        Ok(())
    }

    /// add a template named `name` under `parent` whose `.template` is `definition`
    ///
    /// # Errors
    /// [`FfiCloudError::Invalid`] if `parent` is not a parent.
    pub fn template(
        &self,
        id: String,
        name: String,
        parent: String,
        definition: Vec<u8>,
    ) -> Result<(), FfiCloudError> {
        lock(&self.0).template(&id, &name, parent_of(&parent)?, &definition);
        Ok(())
    }

    /// add an item made of exactly `files`
    pub fn files(&self, id: String, files: Vec<FfiSeededFile>) {
        let listed: Vec<(&str, &[u8])> = files
            .iter()
            .map(|file| (file.name.as_str(), file.bytes.as_slice()))
            .collect();
        lock(&self.0).files(&id, &listed);
    }

    /// add the account the benchmarks share, of `items` items, its notebooks drawn from
    /// `pages` in turn
    pub fn sample_account(&self, items: u32, pages: Vec<Vec<u8>>) {
        let listed: Vec<&[u8]> = pages.iter().map(Vec::as_slice).collect();
        lock(&self.0).sample_account(items, &listed);
    }

    /// write every item added in one root write, and start again from none
    ///
    /// # Errors
    /// [`FfiCloudError::Unchanged`] if the account's root index is not one.
    pub fn put(&self) -> Result<(), FfiCloudError> {
        Ok(lock(&self.0).put()?)
    }
}

/// an item's `.metadata` to edit, written back as another device would by `put`
#[derive(Debug, uniffi::Object)]
pub struct FfiMetadataEdit(Mutex<testing::MetadataEdit>);

#[uniffi::export]
impl FfiMetadataEdit {
    /// set the name shown on the device
    pub fn set_name(&self, name: String) {
        lock(&self.0).set_name(&name);
    }

    /// set where the item lives
    ///
    /// # Errors
    /// [`FfiCloudError::Invalid`] if `parent` is not a parent.
    pub fn set_parent(&self, parent: String) -> Result<(), FfiCloudError> {
        lock(&self.0).set_parent(parent_of(&parent)?);
        Ok(())
    }

    /// set whether the item is starred
    pub fn set_starred(&self, starred: bool) {
        lock(&self.0).set_starred(starred);
    }

    /// set whether the item is deleted
    pub fn set_deleted(&self, deleted: bool) {
        lock(&self.0).set_deleted(deleted);
    }

    /// set when the item last changed, in epoch milliseconds
    pub fn set_last_modified(&self, millis: u64) {
        lock(&self.0).set_last_modified(millis);
    }

    /// write the `.metadata` back, giving the hash of the item's new index
    ///
    /// # Errors
    /// [`FfiCloudError::Unchanged`] if the account no longer has the item or cannot read its
    /// index.
    pub fn put(&self) -> Result<String, FfiCloudError> {
        Ok(lock(&self.0).put()?.to_string())
    }
}

/// how a packed answer starts: the answer, or why there is none
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
enum Answered {
    /// a status, two bytes little-endian, and the body
    Response = 0,
    /// the request failed at the transport; the description follows
    Unreachable = 1,
    /// the request was not packed as a lane's; the description follows
    Invalid = 2,
}

/// the buffers one request at a time is packed into, and its answer out of
#[derive(Debug, Default)]
struct Lane {
    /// where the platform packs a request: the method (0 for GET, 1 for PUT, 2 for POST), the
    /// url, the number of headers, each header's name and value, then 0 for no body or 1 and
    /// the body; each count and length four bytes little-endian, each ahead of its bytes
    request: Vec<u8>,
    /// where an answer is packed, as [`Answered`] says
    response: Vec<u8>,
    /// an answer too long for `response`, until the platform makes room for it
    pending: Vec<u8>,
}

/// every lane, by number; one in use is taken out until its answer is packed
static LANES: Mutex<Vec<Option<Lane>>> = Mutex::new(Vec::new());

/// a buffer of `capacity` bytes and its address
fn buffer(capacity: u64) -> Result<(Vec<u8>, u64), FfiCloudError> {
    let mut bytes = vec![0; usize::try_from(capacity).map_err(invalid)?];
    let address = u64::try_from(bytes.as_mut_ptr().expose_provenance()).map_err(invalid)?;
    Ok((bytes, address))
}

/// run `change` on the free lane `lane`
fn with_lane<T>(
    lane: u64,
    change: impl FnOnce(&mut Lane) -> Result<T, FfiCloudError>,
) -> Result<T, FfiCloudError> {
    let mut lanes = lock(&LANES);
    let held = usize::try_from(lane)
        .ok()
        .and_then(|index| lanes.get_mut(index))
        .and_then(Option::as_mut)
        .ok_or_else(|| invalid("no such lane, or one in use"))?;
    change(held)
}

/// a new lane, by its number, whose buffers hold nothing until given room
#[uniffi::export]
#[must_use]
pub fn cloud_lane_new() -> u64 {
    let mut lanes = lock(&LANES);
    lanes.push(Some(Lane::default()));
    u64::try_from(lanes.len()).map_or(u64::MAX, |count| count.saturating_sub(1))
}

/// make the lane `lane`'s request buffer `capacity` bytes, giving its address
///
/// # Errors
/// [`FfiCloudError::Invalid`] if there is no such lane free.
#[uniffi::export]
pub fn cloud_lane_request(lane: u64, capacity: u64) -> Result<u64, FfiCloudError> {
    with_lane(lane, |held| {
        let (bytes, address) = buffer(capacity)?;
        held.request = bytes;
        Ok(address)
    })
}

/// make the lane `lane`'s answer buffer `capacity` bytes, holding the answer that did not fit
/// if there is one, giving its address
///
/// # Errors
/// [`FfiCloudError::Invalid`] if there is no such lane free, or the answer waiting is longer.
#[uniffi::export]
pub fn cloud_lane_response(lane: u64, capacity: u64) -> Result<u64, FfiCloudError> {
    with_lane(lane, |held| {
        let (mut bytes, address) = buffer(capacity)?;
        let pending = std::mem::take(&mut held.pending);
        bytes
            .get_mut(..pending.len())
            .ok_or_else(|| invalid("the answer waiting is longer"))?
            .copy_from_slice(&pending);
        held.response = bytes;
        Ok(address)
    })
}

/// answer the request packed in the first `length` bytes of the lane `lane`'s request buffer
/// as the cloud numbered `cloud` would, packing the answer into the lane's answer buffer
///
/// Gives the answer's length, or where it does not fit its length negated, for
/// [`cloud_lane_response`] to make room for; `i64::MIN` if there is no such lane free.
#[uniffi::export]
#[must_use]
pub fn cloud_lane_answer(cloud: u64, lane: u64, length: u64) -> i64 {
    let Ok(index) = usize::try_from(lane) else {
        return i64::MIN;
    };
    // out of the table while in use, so other lanes answer meanwhile
    let Some(mut held) = lock(&LANES).get_mut(index).and_then(Option::take) else {
        return i64::MIN;
    };
    let found = lock(&CLOUDS).get(&cloud).cloned();
    let packed = match found {
        Some(cloud) => pack_answer(&cloud, &held.request, length),
        None => packed_failure(Answered::Invalid, "no such cloud"),
    };
    let size = i64::try_from(packed.len()).unwrap_or(i64::MAX);
    let answer = if let Some(room) = held.response.get_mut(..packed.len()) {
        room.copy_from_slice(&packed);
        size
    } else {
        held.pending = packed;
        size.saturating_neg()
    };
    if let Some(slot) = lock(&LANES).get_mut(index) {
        *slot = Some(held);
    }
    answer
}

/// an answer that says why there is none
fn packed_failure(kind: Answered, description: &str) -> Vec<u8> {
    let mut packed = vec![kind as u8];
    packed.extend_from_slice(description.as_bytes());
    packed
}

/// the cloud's answer to the request packed in the first `length` bytes of `request`, packed
fn pack_answer(cloud: &testing::FakeCloud, request: &[u8], length: u64) -> Vec<u8> {
    let unpacked = usize::try_from(length)
        .ok()
        .and_then(|length| request.get(..length))
        .and_then(unpack_request);
    match unpacked.map(|request| cloud.answer(&request)) {
        None => packed_failure(Answered::Invalid, "the request is not packed as a lane's"),
        Some(Ok(response)) => {
            let mut packed = Vec::with_capacity(response.body.len().saturating_add(3));
            packed.push(Answered::Response as u8);
            packed.extend_from_slice(&response.status.to_le_bytes());
            packed.extend_from_slice(&response.body);
            packed
        }
        Some(Err(unreachable)) => packed_failure(Answered::Unreachable, &unreachable.to_string()),
    }
}

/// the `count` bytes `packed` starts with, reading them off
fn take<'packed>(packed: &mut &'packed [u8], count: usize) -> Option<&'packed [u8]> {
    let (head, rest) = packed.split_at_checked(count)?;
    *packed = rest;
    Some(head)
}

/// the four-byte count or length `packed` starts with, reading it off
fn take_count(packed: &mut &[u8]) -> Option<usize> {
    let bytes: [u8; 4] = take(packed, 4)?.try_into().ok()?;
    usize::try_from(u32::from_le_bytes(bytes)).ok()
}

/// the text `packed` starts with, its length ahead of it, reading it off
fn take_text<'packed>(packed: &mut &'packed [u8]) -> Option<&'packed str> {
    let length = take_count(packed)?;
    std::str::from_utf8(take(packed, length)?).ok()
}

/// the request a lane's request buffer holds, packed as [`Lane::request`] says
fn unpack_request(mut packed: &[u8]) -> Option<Request> {
    let method = match take(&mut packed, 1)? {
        [0] => Method::Get,
        [1] => Method::Put,
        [2] => Method::Post,
        _ => return None,
    };
    let url = take_text(&mut packed)?.to_owned();
    let count = take_count(&mut packed)?;
    let mut headers = Vec::with_capacity(count.min(packed.len()));
    for _ in 0..count {
        let name = header_name(take_text(&mut packed)?);
        headers.push((name, Arc::from(take_text(&mut packed)?)));
    }
    let body = match take(&mut packed, 1)? {
        [0] => None,
        [1] => {
            let length = take_count(&mut packed)?;
            Some(rmapi::Bytes::copy_from_slice(take(&mut packed, length)?))
        }
        _ => return None,
    };
    packed
        .is_empty()
        .then(|| Request::new(method, url, headers, body))
}

uniffi::setup_scaffolding!();
