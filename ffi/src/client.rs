//! the client: one call per command, over the host's platform
//!
//! One `FfiClient` holds the core's client, alone or inside the library it was loaded into,
//! which shares it, as does every file read through it. Once a library is loaded, every call
//! on the `FfiClient` reaches the library's client. Signing out drops both.

use std::ops::Deref;
use std::sync::{Arc, Mutex, PoisonError, RwLock};

use std::collections::HashMap;

use rmapi::files::{Content, CoverPage, PageHighlights, PageMetadata};
use rmapi::library::{Library, LoadFailed};
use rmapi::raw::{Generation, RootInfo};
use rmapi::{
    ArchiveOptions, Batch, Client, ClientFiles as _, ClientHighlights, ClientOptions,
    ClientPageMetadata, ConnectCode, Destination, DeviceDescription, DeviceId, DeviceToken,
    DocumentBody, DocumentOptions, FileHash, ItemId, ItemRef, ListedItem, ListedItemWithContent,
    ManyResult, OnConflict, PageId, RegisterOptions, SessionToken, StoredBody, TypedRef, kind,
};

use crate::bytes::Bytes;
use crate::error::{
    Account, FfiAccountError, FfiBodyError, FfiCreateDocumentError, FfiCreateError, FfiError,
    FfiExportError, FfiImportError, FfiItemError, FfiKindError, FfiMoveError, FfiMoveManyError,
    FfiOtherDeviceError, FfiPageError, FfiParseError, FfiPullError, FfiPurgeItemsError,
    FfiPushError, FfiPutPageError, FfiRestoreError, Kinded as _,
};
use crate::files::{
    FfiBodyKind, FfiContent, FfiCoverPage, FfiDocumentContent, FfiFolderContent, FfiMetadata,
    FfiPageData, FfiPageHighlights, FfiPageHighlightsFile, FfiPageMetadata, FfiPageMetadataFile,
    FfiTemplate, FfiTemplateContent, FfiZoom, from_json, spelled,
};
use crate::held::{FfiHeldRun, Held as _, Shared, Taken, take};
use crate::ids::{FfiItemKind, FfiRef, WrongKind};
use crate::notifications::FfiNotifications;
use crate::page::{FfiPage, TakenPage, take_page};
use crate::platform::{FfiBody, FfiPlatform, ForeignPlatform, TransportError};
use crate::raw::{FfiDownloadListener, FfiRootIndex, hearing_download};
use crate::views::ItemListing;
use rmapi::files::FileName;

/// the core's client over this crate's platform
pub(crate) type CoreClient = Client<ForeignPlatform>;

/// the core's library over this crate's platform
pub(crate) type CoreLibrary = Library<ForeignPlatform>;

/// where the client lives
enum Holder {
    /// on its own
    Client(Arc<CoreClient>),
    /// inside a library
    Library(Arc<CoreLibrary>),
    /// moved into a library that is loading
    Loading,
    /// signed out with its library; the client, without its tokens, only pushes a batch of
    /// files with no edits, which sends nothing
    SignedOut(Arc<CoreClient>),
}

/// whether a client can take calls
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiClientState {
    /// on its own or inside its library
    Usable,
    /// moved into a library that is loading
    Loading,
    /// its library signed out
    SignedOut,
}

/// the client while a call uses it, alone or inside its library
#[derive(Clone)]
pub(crate) enum Held {
    /// on its own
    Client(Arc<CoreClient>),
    /// inside a library
    Library(Arc<CoreLibrary>),
}

impl Held {
    /// the client, shared with the files read through it
    pub(crate) fn shared(&self) -> &Arc<CoreClient> {
        match self {
            Self::Client(client) => client,
            Self::Library(library) => library.client(),
        }
    }
}

impl Deref for Held {
    type Target = CoreClient;

    fn deref(&self) -> &CoreClient {
        match self {
            Self::Client(client) => client,
            Self::Library(library) => library.client(),
        }
    }
}

/// the failure of a call after the library signed out, as the core fails one through a client
/// it signed out
pub(crate) fn signed_out<E: From<Account>>() -> E {
    E::from(rmapi::Error::Status {
        status: 401,
        body: rmapi::Bytes::new(),
    })
}

/// what a push does when the account's copy changed since the read
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiOnConflict {
    /// fail with `HashChanged`
    Fail,
    /// merge the edits onto the account's copy and push again
    Merge,
}

impl From<FfiOnConflict> for OnConflict {
    fn from(on_conflict: FfiOnConflict) -> Self {
        match on_conflict {
            FfiOnConflict::Fail => Self::Fail,
            FfiOnConflict::Merge => Self::Merge,
        }
    }
}

/// the options of a client
#[derive(Clone, uniffi::Record)]
pub struct FfiClientOptions {
    /// the token-issuing host
    pub auth_host: String,
    /// the blob and root-index host
    pub raw_host: String,
    /// the ingestion host
    pub upload_host: String,
    /// the most characters of text the cache holds
    pub max_cache_chars: u64,
    /// how many times an edit is retried after a lost race
    pub max_generation_retries: u32,
    /// how many times one request renews a refused session before it fails
    pub max_session_renewals: u32,
    /// the name the client's page-editing id comes from
    pub name: String,
}

impl std::fmt::Debug for FfiClientOptions {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("FfiClientOptions")
            .field("auth_host", &self.auth_host)
            .field("raw_host", &self.raw_host)
            .field("upload_host", &self.upload_host)
            .field("name", &self.name)
            .finish_non_exhaustive()
    }
}

impl From<FfiClientOptions> for ClientOptions {
    fn from(options: FfiClientOptions) -> Self {
        Self {
            auth_host: options.auth_host.into(),
            raw_host: options.raw_host.into(),
            upload_host: options.upload_host.into(),
            max_cache_chars: usize::try_from(options.max_cache_chars).unwrap_or(usize::MAX),
            max_generation_retries: options.max_generation_retries,
            max_session_renewals: options.max_session_renewals,
            name: options.name.into(),
        }
    }
}

/// the default options of a client
#[uniffi::export]
#[must_use]
pub fn default_client_options() -> FfiClientOptions {
    let defaults = ClientOptions::default();
    FfiClientOptions {
        auth_host: defaults.auth_host.into_owned(),
        raw_host: defaults.raw_host.into_owned(),
        upload_host: defaults.upload_host.into_owned(),
        max_cache_chars: defaults.max_cache_chars as u64,
        max_generation_retries: defaults.max_generation_retries,
        max_session_renewals: defaults.max_session_renewals,
        name: defaults.name.into_owned(),
    }
}

/// a client of one account
#[derive(uniffi::Object)]
pub struct FfiClient {
    holder: RwLock<Holder>,
    // the last failed load, until `take_failed_load` hands it on
    failed_load: Mutex<Option<LoadFailed<ForeignPlatform>>>,
}

impl std::fmt::Debug for FfiClient {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("FfiClient")
    }
}

impl FfiClient {
    fn holding(client: CoreClient) -> Arc<Self> {
        Arc::new(Self {
            holder: RwLock::new(Holder::Client(Arc::new(client))),
            failed_load: Mutex::new(None),
        })
    }

    /// the client, for one call, or `None` after the library signed out
    pub(crate) fn held(&self) -> Option<Held> {
        match &*self.holder.read().unwrap_or_else(PoisonError::into_inner) {
            Holder::Client(client) => Some(Held::Client(Arc::clone(client))),
            Holder::Library(library) => Some(Held::Library(Arc::clone(library))),
            Holder::Loading | Holder::SignedOut(_) => None,
        }
    }

    /// the client, for one call, or the family's failure after the library signed out
    pub(crate) fn client<E: From<Account>>(&self) -> Result<Held, E> {
        self.held().ok_or_else(signed_out)
    }

    /// the library the client was loaded into, if it was and has not signed out
    pub(crate) fn library(&self) -> Option<Arc<CoreLibrary>> {
        match &*self.holder.read().unwrap_or_else(PoisonError::into_inner) {
            Holder::Library(library) => Some(Arc::clone(library)),
            Holder::Client(_) | Holder::Loading | Holder::SignedOut(_) => None,
        }
    }

    /// the client to push a batch with, signed out too, as the core pushes a batch of files
    /// with no edits after a sign-out; `None` while it is loading
    fn batch_client(&self) -> Option<Arc<CoreClient>> {
        match &*self.holder.read().unwrap_or_else(PoisonError::into_inner) {
            Holder::Client(client) | Holder::SignedOut(client) => Some(Arc::clone(client)),
            Holder::Library(library) => Some(Arc::clone(library.client())),
            Holder::Loading => None,
        }
    }

    /// whether the library the client was loaded into signed out
    pub(crate) fn is_signed_out(&self) -> bool {
        matches!(
            *self.holder.read().unwrap_or_else(PoisonError::into_inner),
            Holder::SignedOut(_)
        )
    }

    /// the client, to load a library with, if it is on its own; the client takes no calls
    /// until `put_back` or `loaded` follows
    pub(crate) fn take_client(&self) -> Option<Arc<CoreClient>> {
        let mut holder = self.holder.write().unwrap_or_else(PoisonError::into_inner);
        match std::mem::replace(&mut *holder, Holder::Loading) {
            Holder::Client(client) => Some(client),
            other => {
                *holder = other;
                None
            }
        }
    }

    /// hold `client` on its own again, after a load failed
    pub(crate) fn put_back(&self, client: Arc<CoreClient>) {
        *self.holder.write().unwrap_or_else(PoisonError::into_inner) = Holder::Client(client);
    }

    /// keep `failed`, whose client this holds on its own again, until `take_failed_load`
    pub(crate) fn failed(&self, failed: LoadFailed<ForeignPlatform>) {
        *self
            .failed_load
            .lock()
            .unwrap_or_else(PoisonError::into_inner) = Some(failed);
    }

    /// the failed load `failed` kept, once
    pub(crate) fn take_failed_load(&self) -> Option<LoadFailed<ForeignPlatform>> {
        self.failed_load
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .take()
    }

    /// hold the library the client was loaded into
    pub(crate) fn loaded(&self, library: Arc<CoreLibrary>) {
        *self.holder.write().unwrap_or_else(PoisonError::into_inner) = Holder::Library(library);
    }

    /// the library on its own, moved out to sign out, if no call holds it; the client stays
    /// signed out after
    pub(crate) fn take_library(&self) -> Option<CoreLibrary> {
        let mut holder = self.holder.write().unwrap_or_else(PoisonError::into_inner);
        match std::mem::replace(&mut *holder, Holder::Loading) {
            Holder::Library(library) => match Arc::try_unwrap(library) {
                Ok(library) => {
                    *holder = Holder::SignedOut(Arc::clone(library.client()));
                    Some(library)
                }
                Err(library) => {
                    *holder = Holder::Library(library);
                    None
                }
            },
            other => {
                *holder = other;
                None
            }
        }
    }
}

#[uniffi::export]
impl FfiClient {
    /// whether the client can take calls
    #[must_use]
    pub fn state(&self) -> FfiClientState {
        match &*self.holder.read().unwrap_or_else(PoisonError::into_inner) {
            Holder::Client(_) | Holder::Library(_) => FfiClientState::Usable,
            Holder::Loading => FfiClientState::Loading,
            Holder::SignedOut(_) => FfiClientState::SignedOut,
        }
    }

    /// make a client of a device token that fetches a session when a call first needs one
    #[uniffi::constructor]
    #[must_use]
    pub fn new(
        platform: Arc<dyn FfiPlatform>,
        token: DeviceToken,
        options: FfiClientOptions,
    ) -> Arc<Self> {
        Self::holding(Client::new(
            ForeignPlatform::new(platform),
            &token,
            &options.into(),
        ))
    }

    /// make a client with a session token from earlier
    #[uniffi::constructor]
    #[must_use]
    pub fn from_session(
        platform: Arc<dyn FfiPlatform>,
        session: SessionToken,
        options: FfiClientOptions,
    ) -> Arc<Self> {
        Self::holding(Client::from_session(
            ForeignPlatform::new(platform),
            session,
            &options.into(),
        ))
    }

    /// this client's device
    ///
    /// # Errors
    /// `FfiError::Account` after the library signed out.
    pub fn device_id(&self) -> Result<DeviceId, FfiError> {
        Ok(self.client::<FfiError>()?.device_id().clone())
    }

    /// use `session` from now on
    ///
    /// # Errors
    /// `FfiOtherDeviceError::OtherDevice` for a session of another device.
    pub fn set_session(&self, session: SessionToken) -> Result<(), FfiOtherDeviceError> {
        match self.held() {
            Some(client) => client.set_session(session).map_err(Into::into),
            None => Ok(()),
        }
    }
}

/// the root's state: the hash of its index and its generation
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiRootInfo {
    /// the hash of the root index
    pub hash: FileHash,
    /// the generation, which increments on every root write
    pub generation: Generation,
    /// the index format the account uses
    pub schema_version: u32,
}

impl From<RootInfo> for FfiRootInfo {
    fn from(info: RootInfo) -> Self {
        Self {
            hash: info.hash,
            generation: info.generation,
            schema_version: info.schema_version.into(),
        }
    }
}

/// an item a listing could not read
#[derive(Debug, uniffi::Record)]
pub struct FfiUnreadable {
    /// the item
    pub item: FfiRef,
    /// why
    pub error: FfiAccountError,
    /// the core's message
    pub description: String,
}

/// every item of the account
#[derive(Debug, uniffi::Record)]
pub struct FfiListing {
    /// the items read, in listing order
    pub items: ItemListing,
    /// each item's files, as objects
    pub files: Arc<FfiListedFiles>,
    /// the items that could not be read
    pub unreadable: Vec<FfiUnreadable>,
}

/// the items a listing read, kept to make an item's files into objects when asked for
#[derive(Debug)]
enum Listed {
    Metadata(Vec<ListedItem>),
    WithContent(Vec<ListedItemWithContent>),
}

/// the files of a listing's items, made into objects one at a time
#[derive(Debug, uniffi::Object)]
pub struct FfiListedFiles(Listed);

#[uniffi::export]
impl FfiListedFiles {
    /// the `.metadata` of the item at `index`, or `None` past the end
    #[must_use]
    pub fn metadata(&self, index: u32) -> Option<Arc<FfiMetadata>> {
        let index = usize::try_from(index).ok()?;
        let metadata = match &self.0 {
            Listed::Metadata(items) => items.get(index)?.metadata(),
            Listed::WithContent(items) => items.get(index)?.metadata(),
        };
        Some(FfiMetadata::wrap(metadata.clone()))
    }

    /// the `.content` of the item at `index`, or `None` past the end or when the listing did
    /// not read it
    #[must_use]
    pub fn content(&self, index: u32) -> Option<FfiContent> {
        let Listed::WithContent(items) = &self.0 else {
            return None;
        };
        let content = match items.get(usize::try_from(index).ok()?)? {
            ListedItemWithContent::Document { content, .. } => Content::Document(content.clone()),
            ListedItemWithContent::Folder { content, .. } => Content::Folder(content.clone()),
            ListedItemWithContent::Template { content, .. } => Content::Template(content.clone()),
            _ => return None,
        };
        Some(content.into())
    }
}

/// where a new or moved item goes
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiDestination {
    /// the top level of the account
    Root,
    /// the trash
    Trash,
    /// a folder
    Folder {
        /// the folder
        folder: FfiRef,
    },
}

impl FfiDestination {
    /// the core's destination
    fn core(self) -> Result<Destination, WrongKind> {
        Ok(match self {
            Self::Root => Destination::Root,
            Self::Trash => Destination::Trash,
            Self::Folder { folder } => Destination::Folder(folder.folder()?),
        })
    }
}

/// what an edit of many items did
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiManyResult {
    /// the items edited, at their new states
    pub done: Vec<FfiRef>,
    /// the items that changed since they were read, at their current states
    pub changed: Vec<FfiRef>,
    /// the items the account no longer lists
    pub not_found: Vec<FfiRef>,
}

impl FfiManyResult {
    /// the result, each reference of the kind of the one given for its item
    fn of<K: kind::Kind>(result: &ManyResult<K>, given: &[FfiRef]) -> Self {
        let kinds: HashMap<ItemId, Option<FfiItemKind>> =
            given.iter().map(|item| (item.id, item.kind)).collect();
        let kinded = |items: &[ItemRef<K>]| -> Vec<FfiRef> {
            items
                .iter()
                .map(|item| FfiRef::kinded(*item, kinds.get(&item.id()).copied().flatten()))
                .collect()
        };
        Self {
            done: kinded(result.done()),
            changed: kinded(result.changed()),
            not_found: kinded(result.not_found()),
        }
    }
}

/// a pdf or epub the platform's store holds, which a new document can be made from
#[derive(Debug, Clone, Copy, uniffi::Object)]
pub struct FfiStoredBody(pub(crate) StoredBody);

#[uniffi::export]
impl FfiStoredBody {
    /// its SHA-256, which the store holds it under
    #[must_use]
    pub const fn sha256(&self) -> FileHash {
        self.0.sha256()
    }

    /// what kind of file it is
    #[must_use]
    pub fn kind(&self) -> FfiBodyKind {
        self.0.kind().into()
    }

    /// its size in bytes
    #[must_use]
    pub const fn size(&self) -> u64 {
        self.0.size()
    }
}

/// the body of a new document
#[derive(Debug, uniffi::Enum)]
pub enum FfiDocumentBody {
    /// one a `store_body` put in the platform's store
    Stored {
        /// the body
        body: Arc<FfiStoredBody>,
    },
    /// one the caller hands in
    Given {
        /// the body
        body: FfiBody,
        /// what kind of file it is
        kind: FfiBodyKind,
    },
}

/// the options of a new document
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiDocumentOptions {
    /// whether to star it
    pub starred: bool,
    /// the page the thumbnail comes from
    pub cover: FfiCoverPage,
    /// the authors
    pub authors: Option<Vec<String>>,
    /// the title
    pub title: Option<String>,
    /// the publication date
    pub publication_date: Option<String>,
    /// the publisher
    pub publisher: Option<String>,
    /// extra metadata, as a JSON object
    pub extra_metadata: Option<String>,
    /// the font, or empty for the device's own
    pub font_name: String,
    /// the line height, or none for the device's own
    pub line_height: Option<u32>,
    /// the margin in pixels
    pub margins: u32,
    /// how the page is laid out, as the file spells it
    pub orientation: String,
    /// the tags
    pub tags: Vec<String>,
    /// how text is aligned, as the file spells it
    pub text_alignment: String,
    /// the font size
    pub text_scale: f64,
    /// how the document is scaled to the screen
    pub zoom: FfiZoom,
    /// the adaptive contrast filter, as the file spells it
    pub background_filter: Option<String>,
}

/// what a new document's core options borrow, read out of its ffi options
pub(crate) struct DocumentOptionParts<'options> {
    /// the options
    options: &'options FfiDocumentOptions,
    /// the extra metadata, parsed
    extra: Option<serde_json::Map<String, serde_json::Value>>,
    /// the authors
    authors: Option<Vec<&'options str>>,
    /// the tags
    tags: Vec<&'options str>,
}

impl<'options> DocumentOptionParts<'options> {
    /// read `options`, failing if its extra metadata is not a JSON object
    pub(crate) fn read(options: &'options FfiDocumentOptions) -> Result<Self, FfiParseError> {
        Ok(Self {
            options,
            extra: options
                .extra_metadata
                .as_deref()
                .map(from_json)
                .transpose()?,
            authors: options
                .authors
                .as_ref()
                .map(|authors| authors.iter().map(String::as_str).collect()),
            tags: options.tags.iter().map(String::as_str).collect(),
        })
    }

    /// the core's options
    pub(crate) fn core(&self) -> DocumentOptions<'_> {
        let options = self.options;
        DocumentOptions {
            starred: options.starred,
            cover: options.cover.into(),
            authors: self.authors.as_deref(),
            title: options.title.as_deref(),
            publication_date: options.publication_date.as_deref(),
            publisher: options.publisher.as_deref(),
            extra_metadata: self.extra.as_ref(),
            font_name: &options.font_name,
            line_height: options.line_height,
            margins: options.margins,
            orientation: spelled(options.orientation.clone()),
            tags: &self.tags,
            text_alignment: spelled(options.text_alignment.clone()),
            text_scale: options.text_scale,
            zoom: options.zoom.clone().into(),
            background_filter: options.background_filter.clone().map(spelled),
        }
    }
}

/// the default options of a new document
#[uniffi::export]
#[must_use]
pub fn default_document_options() -> FfiDocumentOptions {
    let defaults = DocumentOptions::default();
    FfiDocumentOptions {
        starred: defaults.starred,
        cover: match defaults.cover {
            CoverPage::Page(index) => FfiCoverPage::Page { index },
            CoverPage::LastVisited => FfiCoverPage::LastVisited,
        },
        authors: None,
        title: None,
        publication_date: None,
        publisher: None,
        extra_metadata: None,
        font_name: defaults.font_name.to_owned(),
        line_height: defaults.line_height,
        margins: defaults.margins,
        orientation: defaults.orientation.as_str().to_owned(),
        tags: Vec::new(),
        text_alignment: defaults.text_alignment.as_str().to_owned(),
        text_scale: defaults.text_scale,
        zoom: FfiZoom::BestFit,
        background_filter: None,
    }
}

/// the options of a document made from an archive
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiArchiveOptions {
    /// where it goes, or none for where it was archived from
    pub parent: Option<FfiDestination>,
    /// its name, or none for the archived name
    pub name: Option<String>,
    /// the most bytes the archive's files may unpack to
    pub max_bytes: u64,
}

/// the most bytes an archive's files may unpack to by default
#[uniffi::export]
#[must_use]
pub const fn default_archive_max_bytes() -> u64 {
    ArchiveOptions::DEFAULT_MAX_BYTES
}

/// a page's metadata file read through the client, as the host holds it
fn held_page_metadata(read: ClientPageMetadata<Shared>) -> FfiPageMetadataFile {
    FfiPageMetadataFile {
        page: read.id(),
        file: FfiPageMetadata::wrap_held(read, Some(FfiItemKind::Document)),
    }
}

/// a page's highlights file read through the client, as the host holds it
fn held_highlights(read: ClientHighlights<Shared>) -> FfiPageHighlightsFile {
    FfiPageHighlightsFile {
        page: read.id(),
        file: FfiPageHighlights::wrap_held(read, Some(FfiItemKind::Document)),
    }
}

#[uniffi::export]
impl FfiClient {
    /// read the root again, returning its state
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn refresh(&self) -> Result<FfiRootInfo, FfiError> {
        Ok(self.client::<FfiError>()?.refresh().await?.into())
    }

    /// the root index the client read last, read again if the root moved
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn root_index(&self) -> Result<Arc<FfiRootIndex>, FfiError> {
        let index = self.client::<FfiError>()?.root_index().await?;
        Ok(FfiRootIndex::wrap(index.as_ref().clone()))
    }

    /// every item's reference
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn list_refs(&self) -> Result<Vec<FfiRef>, FfiError> {
        Ok(self
            .client::<FfiError>()?
            .list_refs()
            .await?
            .map(FfiRef::any)
            .collect())
    }

    /// every item with its `.metadata`, and its `.content` when `with_content`
    ///
    /// # Errors
    /// `FfiError::Account` if the root could not be read.
    pub async fn list_items(&self, with_content: bool) -> Result<FfiListing, FfiError> {
        let client = self.client::<FfiError>()?;
        let unreadable = |(item, error): (ItemRef, Account)| FfiUnreadable {
            item: FfiRef::any(item),
            description: error.to_string(),
            error: error.into(),
        };
        let (items, listed, failed) = if with_content {
            let (items, failed) = client.list_items_with_content().await?.into_parts();
            let buffer = rmapi::views::items::encode_with_content(&items);
            (buffer, Listed::WithContent(items), failed)
        } else {
            let (items, failed) = client.list_items().await?.into_parts();
            (
                rmapi::views::items::encode(&items),
                Listed::Metadata(items),
                failed,
            )
        };
        Ok(FfiListing {
            items: ItemListing(items),
            files: Arc::new(FfiListedFiles(listed)),
            unreadable: failed.into_iter().map(unreadable).collect(),
        })
    }

    /// an item's `.metadata`, held with the client and `item` to push
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn metadata(&self, item: FfiRef) -> Result<Arc<FfiMetadata>, FfiError> {
        let client = self.client::<FfiError>()?;
        let read = client.shared().metadata(item.untyped()).await?;
        Ok(FfiMetadata::wrap_held(read, item.kind))
    }

    /// `item` as a reference of `kind`, if its `.metadata` says it is one
    ///
    /// # Errors
    /// `FfiKindError::WrongKind` if it is of another kind.
    pub async fn check_kind(
        &self,
        item: FfiRef,
        kind: FfiItemKind,
    ) -> Result<FfiRef, FfiKindError> {
        let client = self.client::<FfiKindError>()?;
        let item = item.untyped();
        Ok(match kind {
            FfiItemKind::Document => FfiRef::typed(TypedRef::Document(
                client.check_kind::<kind::Document>(item).await?,
            )),
            FfiItemKind::Folder => FfiRef::typed(TypedRef::Folder(
                client.check_kind::<kind::Folder>(item).await?,
            )),
            FfiItemKind::Template => FfiRef::typed(TypedRef::Template(
                client.check_kind::<kind::Template>(item).await?,
            )),
        })
    }

    /// an item's `.content`, of the item's kind, held with the client and `item` to push
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn content(&self, item: FfiRef) -> Result<FfiContent, FfiError> {
        let client = self.client::<FfiError>()?;
        let shared = client.shared();
        let kind = match item.kind {
            Some(kind) => kind,
            None => shared.metadata(item.untyped()).await?.kind().into(),
        };
        Ok(match kind {
            FfiItemKind::Document => {
                let read = shared.content(ItemRef::<kind::Document>::from_raw(item.id, item.hash));
                FfiContent::Document {
                    content: FfiDocumentContent::wrap_held(read.await?, Some(kind)),
                }
            }
            FfiItemKind::Folder => {
                let read = shared.content(ItemRef::<kind::Folder>::from_raw(item.id, item.hash));
                FfiContent::Folder {
                    content: FfiFolderContent::wrap_held(read.await?, Some(kind)),
                }
            }
            FfiItemKind::Template => {
                let read = shared.content(ItemRef::<kind::Template>::from_raw(item.id, item.hash));
                FfiContent::Template {
                    content: FfiTemplateContent::wrap_held(read.await?, Some(kind)),
                }
            }
        })
    }

    /// write `metadata` with its edits, returning the item's new reference; `metadata` then
    /// holds what was written; `None` while a push, pull or another put holds `metadata`
    ///
    /// # Errors
    /// `FfiItemError::HashChanged` if the `.metadata` changed since `metadata` was read.
    pub async fn put_metadata(
        &self,
        item: FfiRef,
        metadata: Arc<FfiMetadata>,
    ) -> Result<Option<FfiRef>, FfiItemError> {
        let client = self.client::<FfiItemError>()?;
        let Some(mut taken) = metadata.take() else {
            return Ok(None);
        };
        let Some(mut file) = taken.file().cloned() else {
            return Ok(None);
        };
        let written = client
            .put_metadata(item.untyped(), &mut file)
            .await
            .map_err(|error| FfiItemError::from(error).kinded(item.kind))?;
        if let Some(held) = taken.file_mut() {
            *held = file;
        }
        Ok(Some(FfiRef::kinded(written, item.kind)))
    }

    /// write `content` with its edits, returning the item's new reference; `content` then
    /// holds what was written; `None` while a push, pull or another put holds `content`
    ///
    /// # Errors
    /// `FfiItemError::HashChanged` if the `.content` changed since `content` was read.
    pub async fn put_content(
        &self,
        item: FfiRef,
        content: FfiContent,
    ) -> Result<Option<FfiRef>, FfiItemError> {
        let client = self.client::<FfiItemError>()?;
        let Some(mut taken) = content.take() else {
            return Ok(None);
        };
        let Some(mut file) = taken.copy() else {
            return Ok(None);
        };
        let written = client
            .put_content(item.untyped(), &mut file)
            .await
            .map_err(|error| FfiItemError::from(error).kinded(item.kind))?;
        taken.replace(file);
        Ok(Some(FfiRef::kinded(written, item.kind)))
    }

    /// rename an item
    ///
    /// # Errors
    /// `FfiItemError::HashChanged` if the item changed since `item` was read.
    pub async fn rename(&self, item: FfiRef, name: String) -> Result<FfiRef, FfiItemError> {
        let client = self.client::<FfiItemError>()?;
        let written = client
            .rename(item.untyped(), &name)
            .await
            .map_err(|error| FfiItemError::from(error).kinded(item.kind))?;
        Ok(FfiRef::kinded(written, item.kind))
    }

    /// move an item to `destination`
    ///
    /// # Errors
    /// `FfiMoveError` if the item changed or the destination cannot take it.
    pub async fn move_to(
        &self,
        item: FfiRef,
        destination: FfiDestination,
    ) -> Result<FfiRef, FfiMoveError> {
        let client = self.client::<FfiMoveError>()?;
        let written = client
            .move_to(item.untyped(), destination.core()?)
            .await
            .map_err(|error| FfiMoveError::from(error).kinded(item.kind))?;
        Ok(FfiRef::kinded(written, item.kind))
    }

    /// move an item out of the trash to where it was, or the root
    ///
    /// # Errors
    /// `FfiRestoreError` if the item changed or is not in the trash.
    pub async fn restore(&self, item: FfiRef) -> Result<FfiRef, FfiRestoreError> {
        let client = self.client::<FfiRestoreError>()?;
        let written = client
            .restore(item.untyped())
            .await
            .map_err(|error| FfiRestoreError::from(error).kinded(item.kind))?;
        Ok(FfiRef::kinded(written, item.kind))
    }

    /// move an item out of the trash into `folder`
    ///
    /// # Errors
    /// `FfiRestoreError` if the item changed, is not in the trash, or cannot go there.
    pub async fn restore_into(
        &self,
        item: FfiRef,
        folder: FfiRef,
    ) -> Result<FfiRef, FfiRestoreError> {
        let client = self.client::<FfiRestoreError>()?;
        let written = client
            .restore_into(item.untyped(), folder.folder()?)
            .await
            .map_err(|error| FfiRestoreError::from(error).kinded(item.kind))?;
        Ok(FfiRef::kinded(written, item.kind))
    }

    /// move an item to the trash
    ///
    /// # Errors
    /// `FfiItemError::HashChanged` if the item changed since `item` was read.
    pub async fn trash(&self, item: FfiRef) -> Result<FfiRef, FfiItemError> {
        let client = self.client::<FfiItemError>()?;
        let written = client
            .trash(item.untyped())
            .await
            .map_err(|error| FfiItemError::from(error).kinded(item.kind))?;
        Ok(FfiRef::kinded(written, item.kind))
    }

    /// star or unstar an item
    ///
    /// # Errors
    /// `FfiItemError::HashChanged` if the item changed since `item` was read.
    pub async fn star(&self, item: FfiRef, starred: bool) -> Result<FfiRef, FfiItemError> {
        let client = self.client::<FfiItemError>()?;
        let written = client
            .star(item.untyped(), starred)
            .await
            .map_err(|error| FfiItemError::from(error).kinded(item.kind))?;
        Ok(FfiRef::kinded(written, item.kind))
    }

    /// remove an item from the account for good
    ///
    /// # Errors
    /// `FfiItemError::HashChanged` if the item changed since `item` was read.
    pub async fn purge(&self, item: FfiRef) -> Result<(), FfiItemError> {
        let client = self.client::<FfiItemError>()?;
        client
            .purge(item.untyped())
            .await
            .map_err(|error| FfiItemError::from(error).kinded(item.kind))
    }

    /// remove a folder and everything in it from the account for good, returning the ids
    /// purged
    ///
    /// # Errors
    /// `FfiItemError::HashChanged` if the folder changed since `folder` was read.
    pub async fn purge_all(&self, folder: FfiRef) -> Result<Vec<ItemId>, FfiItemError> {
        let client = self.client::<FfiItemError>()?;
        Ok(client.purge_all(folder.folder()?).await?)
    }

    /// remove everything in the trash from the account for good, returning the ids purged
    ///
    /// # Errors
    /// `FfiError::Account` if the write failed.
    pub async fn purge_trash(&self) -> Result<Vec<ItemId>, FfiError> {
        let client = self.client::<FfiError>()?;
        Ok(client.purge_trash().await?)
    }

    /// remove exactly the items `ids`, each in the trash or in a folder there, and not what is
    /// inside them, from the account for good in one write
    ///
    /// # Errors
    /// `FfiPurgeItemsError`, with `NotFound` or `NotInTrash` for an id that is not in the trash;
    /// nothing is removed then.
    pub async fn purge_trash_items(&self, ids: Vec<ItemId>) -> Result<(), FfiPurgeItemsError> {
        let client = self.client::<FfiPurgeItemsError>()?;
        Ok(client.purge_trash_items(&ids).await?)
    }

    /// move many items to `destination` in one write
    ///
    /// # Errors
    /// `FfiMoveManyError` if the destination cannot take them.
    pub async fn move_many(
        &self,
        items: Vec<FfiRef>,
        destination: FfiDestination,
    ) -> Result<FfiManyResult, FfiMoveManyError> {
        let client = self.client::<FfiMoveManyError>()?;
        let untyped: Vec<ItemRef> = items.iter().map(|item| item.untyped()).collect();
        let result = client.move_many(&untyped, destination.core()?).await?;
        Ok(FfiManyResult::of(&result, &items))
    }

    /// move many items to the trash in one write
    ///
    /// # Errors
    /// `FfiError::Account` if the write failed.
    pub async fn trash_many(&self, items: Vec<FfiRef>) -> Result<FfiManyResult, FfiError> {
        let client = self.client::<FfiError>()?;
        let untyped: Vec<ItemRef> = items.iter().map(|item| item.untyped()).collect();
        let result = client.trash_many(&untyped).await?;
        Ok(FfiManyResult::of(&result, &items))
    }

    /// remove many items from the account for good in one write
    ///
    /// # Errors
    /// `FfiError::Account` if the write failed.
    pub async fn purge_many(&self, items: Vec<FfiRef>) -> Result<FfiManyResult, FfiError> {
        let client = self.client::<FfiError>()?;
        let untyped: Vec<ItemRef> = items.iter().map(|item| item.untyped()).collect();
        let result = client.purge_many(&untyped).await?;
        Ok(FfiManyResult::of(&result, &items))
    }

    /// make a pdf or epub document
    ///
    /// # Errors
    /// `FfiCreateDocumentError` if the parent is gone, the body cannot be read or is not in
    /// the store, or the write failed.
    pub async fn create_document(
        &self,
        name: String,
        body: FfiDocumentBody,
        destination: FfiDestination,
        options: FfiDocumentOptions,
    ) -> Result<FfiRef, FfiCreateDocumentError> {
        let client = self.client::<FfiCreateDocumentError>()?;
        let destination = destination.core()?;
        let parts =
            DocumentOptionParts::read(&options).map_err(|error| FfiCreateDocumentError::Body {
                reason: error.to_string(),
                failure: 0,
                description: error.to_string(),
            })?;
        let core = parts.core();
        let created = match &body {
            FfiDocumentBody::Stored { body } => {
                client
                    .create_document(&name, DocumentBody::Stored(body.0), destination, &core)
                    .await?
            }
            FfiDocumentBody::Given { body, kind } => {
                let given = DocumentBody::Given {
                    body,
                    kind: (*kind).into(),
                };
                client
                    .create_document(&name, given, destination, &core)
                    .await?
            }
        };
        Ok(FfiRef::typed(TypedRef::Document(created)))
    }

    /// make a folder
    ///
    /// # Errors
    /// `FfiCreateError` if the parent is gone or the write failed.
    pub async fn create_folder(
        &self,
        name: String,
        destination: FfiDestination,
    ) -> Result<FfiRef, FfiCreateError> {
        let client = self.client::<FfiCreateError>()?;
        let created = client.create_folder(&name, destination.core()?).await?;
        Ok(FfiRef::typed(TypedRef::Folder(created)))
    }

    /// make a template from `template`, named as the definition names it
    ///
    /// # Errors
    /// `FfiCreateError` if the parent is gone or the write failed.
    pub async fn create_template(
        &self,
        template: Arc<FfiTemplate>,
        destination: FfiDestination,
    ) -> Result<FfiRef, FfiCreateError> {
        let client = self.client::<FfiCreateError>()?;
        let created = client
            .create_template(&template.get(), destination.core()?)
            .await?;
        Ok(FfiRef::typed(TypedRef::Template(created)))
    }

    /// read a document's pdf or epub into the platform's store, of `kind` or its own, giving
    /// `listener` each step as it arrives
    ///
    /// # Errors
    /// `FfiBodyError::NoBody` if it has no such body.
    pub async fn store_body(
        &self,
        item: FfiRef,
        kind: Option<FfiBodyKind>,
        listener: Option<Arc<dyn FfiDownloadListener>>,
    ) -> Result<Arc<FfiStoredBody>, FfiBodyError> {
        let client = self.client::<FfiBodyError>()?;
        let stored = client
            .store_body_with_progress(
                item.document()?,
                kind.map(Into::into),
                hearing_download(listener),
            )
            .await?;
        Ok(Arc::new(FfiStoredBody(stored)))
    }

    /// a template's `.template`, held with the client and `item` to push
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn template(&self, item: FfiRef) -> Result<Arc<FfiTemplate>, FfiError> {
        let client = self.client::<FfiError>()?;
        let read = client.shared().template(item.template()?).await?;
        Ok(FfiTemplate::wrap_held(read, Some(FfiItemKind::Template)))
    }

    /// write a template's `.template` with its edits; `template` then holds what was written;
    /// `None` while a push, pull or another put holds `template`
    ///
    /// # Errors
    /// `FfiItemError::HashChanged` if the `.template` changed since `template` was read.
    pub async fn put_template(
        &self,
        item: FfiRef,
        template: Arc<FfiTemplate>,
    ) -> Result<Option<FfiRef>, FfiItemError> {
        let client = self.client::<FfiItemError>()?;
        let Some(mut taken) = template.take() else {
            return Ok(None);
        };
        let Some(mut file) = taken.file().cloned() else {
            return Ok(None);
        };
        let written = client.put_template(item.template()?, &mut file).await?;
        if let Some(held) = taken.file_mut() {
            *held = file;
        }
        Ok(Some(FfiRef::typed(TypedRef::Template(written))))
    }

    /// a document's `.pagedata`, held with the client and `item` to push; a document without
    /// one reads as one that names no template
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn page_data(&self, item: FfiRef) -> Result<Arc<FfiPageData>, FfiError> {
        let client = self.client::<FfiError>()?;
        let read = client.shared().page_data(item.document()?).await?;
        Ok(FfiPageData::wrap_held(read, Some(FfiItemKind::Document)))
    }

    /// write a document's `.pagedata` with its edits, returning the document's new
    /// reference; `data` then holds what was written. `None` while another run holds `data`.
    ///
    /// # Errors
    /// `FfiItemError::HashChanged` if the `.pagedata` changed since `data` was read.
    pub async fn put_page_data(
        &self,
        item: FfiRef,
        data: Arc<FfiPageData>,
    ) -> Result<Option<FfiRef>, FfiItemError> {
        let client = self.client::<FfiItemError>()?;
        let Some(mut taken) = data.take() else {
            return Ok(None);
        };
        let Some(mut file) = taken.file().cloned() else {
            return Ok(None);
        };
        let written = client.put_page_data(item.document()?, &mut file).await?;
        if let Some(held) = taken.file_mut() {
            *held = file;
        }
        Ok(Some(FfiRef::typed(TypedRef::Document(written))))
    }

    /// a page's metadata file, held with the client and `item` to push; a page without one
    /// reads as one with no layers
    ///
    /// # Errors
    /// `FfiPageError::PageNotFound` if the document has no such page.
    pub async fn page_metadata(
        &self,
        item: FfiRef,
        page: PageId,
    ) -> Result<FfiPageMetadataFile, FfiPageError> {
        let client = self.client::<FfiPageError>()?;
        let read = client
            .shared()
            .page_metadata(item.document()?, page)
            .await?;
        Ok(held_page_metadata(read))
    }

    /// every page's metadata file that the document has, in page order, each held as
    /// `page_metadata` holds one
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn all_page_metadata(
        &self,
        item: FfiRef,
    ) -> Result<Vec<FfiPageMetadataFile>, FfiError> {
        let client = self.client::<FfiError>()?;
        let read = client.shared().all_page_metadata(item.document()?).await?;
        Ok(read.into_iter().map(held_page_metadata).collect())
    }

    /// write pages' metadata files in one write, returning the document's new reference; each
    /// file then holds what was written. `None` while another run holds a file.
    ///
    /// # Errors
    /// `FfiPutPageError` if the write failed.
    pub async fn put_many_page_metadata(
        &self,
        item: FfiRef,
        pages: Vec<FfiPageMetadataFile>,
    ) -> Result<Option<FfiRef>, FfiPutPageError> {
        let client = self.client::<FfiPutPageError>()?;
        let Some(mut taken) = pages
            .iter()
            .map(|page| page.file.take())
            .collect::<Option<Vec<_>>>()
        else {
            return Ok(None);
        };
        let Some(mut files) = taken
            .iter()
            .map(|file| file.file().cloned())
            .collect::<Option<Vec<PageMetadata>>>()
        else {
            return Ok(None);
        };
        let written = client
            .put_many_page_metadata(
                item.document()?,
                pages.iter().map(|page| page.page).zip(&mut files),
            )
            .await
            .map_err(|error| FfiPutPageError::of(error, FileName::PageMetadata))?;
        for (held, file) in taken.iter_mut().zip(files) {
            if let Some(held) = held.file_mut() {
                *held = file;
            }
        }
        Ok(Some(FfiRef::typed(TypedRef::Document(written))))
    }

    /// a page's highlights file, held with the client and `item` to push; a page without one
    /// reads as one with none
    ///
    /// # Errors
    /// `FfiPageError::PageNotFound` if the document has no such page.
    pub async fn highlights(
        &self,
        item: FfiRef,
        page: PageId,
    ) -> Result<FfiPageHighlightsFile, FfiPageError> {
        let client = self.client::<FfiPageError>()?;
        let read = client.shared().highlights(item.document()?, page).await?;
        Ok(held_highlights(read))
    }

    /// every page's highlights file that the document has, in page order, each held as
    /// `highlights` holds one
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn all_highlights(
        &self,
        item: FfiRef,
    ) -> Result<Vec<FfiPageHighlightsFile>, FfiError> {
        let client = self.client::<FfiError>()?;
        let read = client.shared().all_highlights(item.document()?).await?;
        Ok(read.into_iter().map(held_highlights).collect())
    }

    /// write pages' highlights files in one write, returning the document's new reference; each
    /// file then holds what was written. `None` while another run holds a file.
    ///
    /// # Errors
    /// `FfiPutPageError` if the write failed.
    pub async fn put_many_highlights(
        &self,
        item: FfiRef,
        pages: Vec<FfiPageHighlightsFile>,
    ) -> Result<Option<FfiRef>, FfiPutPageError> {
        let client = self.client::<FfiPutPageError>()?;
        let Some(mut taken) = pages
            .iter()
            .map(|page| page.file.take())
            .collect::<Option<Vec<_>>>()
        else {
            return Ok(None);
        };
        let Some(mut files) = taken
            .iter()
            .map(|file| file.file().cloned())
            .collect::<Option<Vec<PageHighlights>>>()
        else {
            return Ok(None);
        };
        let written = client
            .put_many_highlights(
                item.document()?,
                pages.iter().map(|page| page.page).zip(&mut files),
            )
            .await
            .map_err(|error| FfiPutPageError::of(error, FileName::Highlights))?;
        for (held, file) in taken.iter_mut().zip(files) {
            if let Some(held) = held.file_mut() {
                *held = file;
            }
        }
        Ok(Some(FfiRef::typed(TypedRef::Document(written))))
    }

    /// every file of a document, zipped
    ///
    /// # Errors
    /// `FfiExportError` if a read failed or the zip could not be written.
    pub async fn document_archive(&self, item: FfiRef) -> Result<Bytes, FfiExportError> {
        let client = self.client::<FfiExportError>()?;
        Ok(Bytes(client.document_archive(item.document()?).await?))
    }

    /// make a document from a `document_archive`
    ///
    /// # Errors
    /// `FfiImportError` if the archive cannot be read or its parent cannot take it.
    pub async fn create_document_from_archive(
        &self,
        archive: Bytes,
        options: FfiArchiveOptions,
    ) -> Result<FfiRef, FfiImportError> {
        let client = self.client::<FfiImportError>()?;
        let core = ArchiveOptions {
            parent: options.parent.map(FfiDestination::core).transpose()?,
            name: options.name.as_deref(),
            max_bytes: options.max_bytes,
        };
        let created = client
            .create_document_from_archive(&archive.0, &core)
            .await?;
        Ok(FfiRef::typed(TypedRef::Document(created)))
    }

    /// drop from the cache what the account no longer holds
    ///
    /// # Errors
    /// `FfiError::Account` if the root could not be read.
    pub async fn prune_cache(&self) -> Result<(), FfiError> {
        Ok(self.client::<FfiError>()?.prune_cache().await?)
    }

    /// the account's sync notifications, which open no socket until the first `next`
    ///
    /// # Errors
    /// `FfiError::Account` after the library signed out.
    pub fn notifications(&self) -> Result<Arc<FfiNotifications>, FfiError> {
        Ok(FfiNotifications::of(self.client::<FfiError>()?))
    }
}

/// a session for `device`
///
/// # Errors
/// `FfiError::Account` if the account refused the device token.
#[uniffi::export]
pub async fn fetch_session(
    platform: Arc<dyn FfiPlatform>,
    device: DeviceToken,
    options: FfiClientOptions,
) -> Result<SessionToken, FfiError> {
    let platform = ForeignPlatform::new(platform);
    Ok(SessionToken::fetch(&platform, &device, &options.into()).await?)
}

/// how a registering client describes itself
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiDeviceDescription {
    /// a windows desktop client
    DesktopWindows,
    /// a macos desktop client
    DesktopMacos,
    /// a linux desktop client
    DesktopLinux,
    /// an android client
    MobileAndroid,
    /// an ios client
    MobileIos,
    /// a browser client
    BrowserChrome,
    /// a reMarkable device
    Remarkable,
}

impl From<FfiDeviceDescription> for DeviceDescription {
    fn from(description: FfiDeviceDescription) -> Self {
        match description {
            FfiDeviceDescription::DesktopWindows => Self::DesktopWindows,
            FfiDeviceDescription::DesktopMacos => Self::DesktopMacos,
            FfiDeviceDescription::DesktopLinux => Self::DesktopLinux,
            FfiDeviceDescription::MobileAndroid => Self::MobileAndroid,
            FfiDeviceDescription::MobileIos => Self::MobileIos,
            FfiDeviceDescription::BrowserChrome => Self::BrowserChrome,
            FfiDeviceDescription::Remarkable => Self::Remarkable,
        }
    }
}

/// register a new device with a one-time code, returning its device token
///
/// # Errors
/// `FfiError::Account` if the account refused the code, and the parse failure of a code that
/// is not eight characters.
#[uniffi::export]
pub async fn register(
    platform: Arc<dyn FfiPlatform>,
    code: String,
    options: FfiClientOptions,
    description: FfiDeviceDescription,
    device_id: Option<DeviceId>,
) -> Result<DeviceToken, FfiError> {
    let platform = ForeignPlatform::new(platform);
    let code = ConnectCode::parse(&code).map_err(|error| {
        FfiError::from(rmapi::Error::Transport(TransportError::Failed {
            reason: error.to_string(),
        }))
    })?;
    let registration = RegisterOptions {
        description: description.into(),
        device_id,
    };
    Ok(DeviceToken::register(&platform, code, &options.into(), &registration).await?)
}

/// a file read through the client, of any kind, for `push_all` and `pull_all`
#[derive(Debug, uniffi::Enum)]
pub enum FfiHeldFile {
    /// an item's `.metadata`
    Metadata {
        /// the file
        file: Arc<FfiMetadata>,
    },
    /// a document's `.content`
    DocumentContent {
        /// the file
        file: Arc<FfiDocumentContent>,
    },
    /// a folder's `.content`
    FolderContent {
        /// the file
        file: Arc<FfiFolderContent>,
    },
    /// a template's `.content`
    TemplateContent {
        /// the file
        file: Arc<FfiTemplateContent>,
    },
    /// a template's `.template`
    Template {
        /// the file
        file: Arc<FfiTemplate>,
    },
    /// a page of a document
    Page {
        /// the page
        page: Arc<FfiPage>,
    },
    /// a document's `.pagedata`
    PageData {
        /// the file
        file: Arc<FfiPageData>,
    },
    /// a page's metadata file
    PageMetadata {
        /// the file
        file: Arc<FfiPageMetadata>,
    },
    /// a page's highlights file
    Highlights {
        /// the file
        file: Arc<FfiPageHighlights>,
    },
}

/// a file of `push_all` or `pull_all`, out for the run
enum TakenFile {
    /// an item's `.metadata`
    Metadata(Taken<Arc<FfiMetadata>>),
    /// a document's `.content`
    DocumentContent(Box<Taken<Arc<FfiDocumentContent>>>),
    /// a folder's `.content`
    FolderContent(Taken<Arc<FfiFolderContent>>),
    /// a template's `.content`
    TemplateContent(Taken<Arc<FfiTemplateContent>>),
    /// a template's `.template`
    Template(Taken<Arc<FfiTemplate>>),
    /// a page of a document
    Page(TakenPage<Arc<FfiPage>>),
    /// a document's `.pagedata`
    PageData(Taken<Arc<FfiPageData>>),
    /// a page's metadata file
    PageMetadata(Taken<Arc<FfiPageMetadata>>),
    /// a page's highlights file
    Highlights(Taken<Arc<FfiPageHighlights>>),
}

/// what a push or pull of many files found
#[derive(Debug, Clone, Copy, uniffi::Enum)]
pub enum FfiBatchRun {
    /// it ran
    Ran,
    /// a push, pull or put of one of the files is running
    Running,
    /// one of the files is no longer held with its client
    NotHeld,
}

impl FfiHeldFile {
    /// the file, out for a run, or why it could not be taken
    fn take(self) -> Result<TakenFile, FfiBatchRun> {
        let running = || FfiBatchRun::Running;
        Ok(match self {
            Self::Metadata { file } => TakenFile::Metadata(take(file).ok_or_else(running)?),
            Self::DocumentContent { file } => {
                TakenFile::DocumentContent(Box::new(take(file).ok_or_else(running)?))
            }
            Self::FolderContent { file } => {
                TakenFile::FolderContent(take(file).ok_or_else(running)?)
            }
            Self::TemplateContent { file } => {
                TakenFile::TemplateContent(take(file).ok_or_else(running)?)
            }
            Self::Template { file } => TakenFile::Template(take(file).ok_or_else(running)?),
            Self::Page { page } => match take_page(Arc::clone(&page)) {
                Some(taken) => TakenFile::Page(taken),
                None => {
                    return Err(match page.refusal() {
                        FfiHeldRun::Running => FfiBatchRun::Running,
                        FfiHeldRun::Ran { .. } | FfiHeldRun::NotHeld => FfiBatchRun::NotHeld,
                    });
                }
            },
            Self::PageData { file } => TakenFile::PageData(take(file).ok_or_else(running)?),
            Self::PageMetadata { file } => TakenFile::PageMetadata(take(file).ok_or_else(running)?),
            Self::Highlights { file } => TakenFile::Highlights(take(file).ok_or_else(running)?),
        })
    }
}

impl TakenFile {
    /// add the file read through the client to `batch`; `Ok(false)` for a file on its own
    ///
    /// # Errors
    /// The core's refusal of the file.
    fn add_to<'files>(
        &'files mut self,
        batch: &mut Batch<'files, ForeignPlatform>,
    ) -> Result<bool, rmapi::AddError> {
        let added = match self {
            Self::Metadata(taken) => taken.held().map(|(held, _)| batch.add(held)),
            Self::DocumentContent(taken) => taken.held().map(|(held, _)| batch.add(held)),
            Self::FolderContent(taken) => taken.held().map(|(held, _)| batch.add(held)),
            Self::TemplateContent(taken) => taken.held().map(|(held, _)| batch.add(held)),
            Self::Template(taken) => taken.held().map(|(held, _)| batch.add(held)),
            Self::Page(taken) => taken.page().map(|page| batch.add(page)),
            Self::PageData(taken) => taken.held().map(|(held, _)| batch.add(held)),
            Self::PageMetadata(taken) => taken.held().map(|(held, _)| batch.add(held)),
            Self::Highlights(taken) => taken.held().map(|(held, _)| batch.add(held)),
        };
        match added {
            Some(added) => added.map(|_| true),
            None => Ok(false),
        }
    }

    /// the item's id, and the file's name in it, or `None` for a file on its own
    fn name(&mut self) -> Option<(ItemId, FileName)> {
        Some(match self {
            Self::Metadata(taken) => taken.held()?.0.name(),
            Self::DocumentContent(taken) => taken.held()?.0.name(),
            Self::FolderContent(taken) => taken.held()?.0.name(),
            Self::TemplateContent(taken) => taken.held()?.0.name(),
            Self::Template(taken) => taken.held()?.0.name(),
            Self::Page(taken) => {
                let page = taken.page()?;
                (page.item().id(), FileName::Page(page.id()))
            }
            Self::PageData(taken) => taken.held()?.0.name(),
            Self::PageMetadata(taken) => taken.held()?.0.name(),
            Self::Highlights(taken) => taken.held()?.0.name(),
        })
    }
}

impl FfiHeldFile {
    /// the address of the file object, the same for one object listed twice
    fn address(&self) -> *const () {
        match self {
            Self::Metadata { file } => Arc::as_ptr(file).cast(),
            Self::DocumentContent { file } => Arc::as_ptr(file).cast(),
            Self::FolderContent { file } => Arc::as_ptr(file).cast(),
            Self::TemplateContent { file } => Arc::as_ptr(file).cast(),
            Self::Template { file } => Arc::as_ptr(file).cast(),
            Self::Page { page } => Arc::as_ptr(page).cast(),
            Self::PageData { file } => Arc::as_ptr(file).cast(),
            Self::PageMetadata { file } => Arc::as_ptr(file).cast(),
            Self::Highlights { file } => Arc::as_ptr(file).cast(),
        }
    }
}

/// every one of `files`, out for a run, or why one could not be taken; an object listed twice
/// is refused as the core refuses two copies of one file
fn take_all<E: From<rmapi::AddError>>(
    files: Vec<FfiHeldFile>,
) -> Result<Result<Vec<TakenFile>, FfiBatchRun>, E> {
    let mut taken: Vec<(*const (), TakenFile)> = Vec::with_capacity(files.len());
    for file in files {
        let address = file.address();
        if let Some((_, first)) = taken.iter_mut().find(|(seen, _)| *seen == address) {
            let Some((id, name)) = first.name() else {
                return Ok(Err(FfiBatchRun::NotHeld));
            };
            return Err(rmapi::AddError::FileTwice { id, file: name }.into());
        }
        match file.take() {
            Ok(out) => taken.push((address, out)),
            Err(refusal) => return Ok(Err(refusal)),
        }
    }
    Ok(Ok(taken.into_iter().map(|(_, out)| out).collect()))
}

#[uniffi::export]
impl FfiClient {
    /// push every one of `files` in one root write, all or none, as the core's
    /// `Batch::push` does, adding each file in turn; after the library signed out, a push of
    /// files with no edits succeeds and sends nothing
    ///
    /// # Errors
    /// `FfiPushError` as the core's push fails; every file and its reference are then left as
    /// they were.
    #[expect(
        clippy::result_large_err,
        reason = "an error crosses to the host by value, so a box would only add a step"
    )]
    pub async fn push_all(
        &self,
        files: Vec<FfiHeldFile>,
        on_conflict: FfiOnConflict,
    ) -> Result<FfiBatchRun, FfiPushError> {
        let client = self.batch_client().ok_or_else(signed_out::<FfiPushError>)?;
        let mut taken = match take_all::<FfiPushError>(files)? {
            Ok(taken) => taken,
            Err(refusal) => return Ok(refusal),
        };
        let mut batch = client.batch();
        for file in &mut taken {
            if !file.add_to(&mut batch)? {
                return Ok(FfiBatchRun::NotHeld);
            }
        }
        batch.push(on_conflict.into()).await?;
        Ok(FfiBatchRun::Ran)
    }

    /// pull every one of `files` from one read of the root, all or none, as the core's
    /// `Batch::pull` does, adding each file in turn
    ///
    /// # Errors
    /// `FfiPullError` as the core's pull fails; every file and its reference are then left as
    /// they were.
    #[expect(
        clippy::result_large_err,
        reason = "an error crosses to the host by value, so a box would only add a step"
    )]
    pub async fn pull_all(&self, files: Vec<FfiHeldFile>) -> Result<FfiBatchRun, FfiPullError> {
        let client = Arc::clone(self.client::<FfiPullError>()?.shared());
        let mut taken = match take_all::<FfiPullError>(files)? {
            Ok(taken) => taken,
            Err(refusal) => return Ok(refusal),
        };
        let mut batch = client.batch();
        for file in &mut taken {
            if !file.add_to(&mut batch)? {
                return Ok(FfiBatchRun::NotHeld);
            }
        }
        batch.pull().await?;
        Ok(FfiBatchRun::Ran)
    }
}
