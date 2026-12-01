//! the protocol operations under the client

use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use rmapi::files::{FileName, FileRole};
use rmapi::platform::BodyFailure;
use rmapi::raw::{
    BlobName, Broadcast, Generation, IndexEntry, IndexEntryKind, ItemIndex, RootEntry, RootIndex,
    RootUpdate, SchemaVersion, SendBodyError, StagedBlob,
};
use rmapi::{DownloadProgress, FileHash, ItemFile, ItemId, PageId, SessionToken, TypedRef};

use crate::bytes::Bytes;
use crate::client::{FfiClient, FfiRootInfo, Held};
use crate::error::{FfiError, FfiOtherDeviceError, FfiParseError, parse_failure};
use crate::files::FfiBodyKind;
use crate::ids::FfiRef;
use crate::platform::{FfiBody, FfiBodyHashes, TransportError};

/// which of an item's files
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiFileName {
    /// `<id>.content`
    Content,
    /// `<id>.metadata`
    Metadata,
    /// `<id>.pagedata`
    PageData,
    /// `<id>.pdf` or `<id>.epub`
    Body {
        /// which
        kind: FfiBodyKind,
    },
    /// `<id>.template`
    Template,
    /// `<id>/<page>.rm`
    Page {
        /// the page
        page: PageId,
    },
    /// `<id>/<page>-metadata.json`
    PageMetadata {
        /// the page
        page: PageId,
    },
    /// `<id>.highlights/<page>.json`
    Highlights {
        /// the page
        page: PageId,
    },
    /// a name of no shape above, whole
    Other {
        /// the name
        name: String,
    },
}

impl FfiFileName {
    /// the host's view of `name`, a file of `item`
    pub(crate) fn of(item: ItemId, name: &FileName) -> Self {
        match name {
            FileName::Role(FileRole::Content) => Self::Content,
            FileName::Role(FileRole::Metadata) => Self::Metadata,
            FileName::Role(FileRole::PageData) => Self::PageData,
            FileName::Role(FileRole::Body(kind)) => Self::Body {
                kind: (*kind).into(),
            },
            FileName::Role(FileRole::Template) => Self::Template,
            FileName::Page(page) => Self::Page { page: *page },
            FileName::PageMetadata(page) => Self::PageMetadata { page: *page },
            FileName::Highlights(page) => Self::Highlights { page: *page },
            other => Self::Other {
                name: other.display(item).to_string(),
            },
        }
    }

    /// the core's name, of a file of `item`
    fn core(&self, item: ItemId) -> FileName {
        match self {
            Self::Content => FileName::Role(FileRole::Content),
            Self::Metadata => FileName::Role(FileRole::Metadata),
            Self::PageData => FileName::Role(FileRole::PageData),
            Self::Body { kind } => FileName::Role(FileRole::Body((*kind).into())),
            Self::Template => FileName::Role(FileRole::Template),
            Self::Page { page } => FileName::Page(*page),
            Self::PageMetadata { page } => FileName::PageMetadata(*page),
            Self::Highlights { page } => FileName::Highlights(*page),
            Self::Other { name } => FileName::parse(item, name),
        }
    }
}

/// the name `name` of a file of `item` has in its index
#[uniffi::export]
#[must_use]
pub fn file_name_text(item: ItemId, name: FfiFileName) -> String {
    name.core(item).display(item).to_string()
}

/// the name of a file of `item` that its index lists as `text`
#[uniffi::export]
#[must_use]
pub fn file_name_of(item: ItemId, text: String) -> FfiFileName {
    FfiFileName::of(item, &FileName::parse(item, &text))
}

/// one file of an item
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiItemFile {
    /// the item
    pub id: ItemId,
    /// which of its files
    pub name: FfiFileName,
    /// its hash
    pub hash: FileHash,
    /// its size in bytes
    pub size: u64,
}

impl From<&ItemFile> for FfiItemFile {
    fn from(file: &ItemFile) -> Self {
        Self {
            id: file.id,
            name: FfiFileName::of(file.id, &file.name),
            hash: file.hash,
            size: file.size,
        }
    }
}

impl FfiItemFile {
    /// the core's file
    fn core(&self) -> ItemFile {
        ItemFile::new(self.id, self.name.core(self.id), self.hash, self.size)
    }
}

/// a line of an index the core gives no meaning to
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiIndexEntry {
    /// whether it points at an index rather than a file
    pub is_index: bool,
    /// its hash
    pub hash: FileHash,
    /// its name
    pub name: String,
    /// the number of files below it
    pub subfiles: u32,
    /// its size in bytes
    pub size: u64,
}

impl From<&IndexEntry> for FfiIndexEntry {
    fn from(entry: &IndexEntry) -> Self {
        Self {
            is_index: entry.kind == IndexEntryKind::Index,
            hash: entry.hash,
            name: entry.name.clone(),
            subfiles: entry.subfiles,
            size: entry.size,
        }
    }
}

/// one item of the root index
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiRootEntry {
    /// the item
    pub id: ItemId,
    /// the hash of its index
    pub hash: FileHash,
    /// the number of files it lists
    pub subfiles: u32,
    /// the size in bytes of all its files
    pub size: u64,
}

impl From<&RootEntry> for FfiRootEntry {
    fn from(entry: &RootEntry) -> Self {
        Self {
            id: entry.id,
            hash: entry.hash,
            subfiles: entry.subfiles,
            size: entry.size,
        }
    }
}

impl From<FfiRootEntry> for RootEntry {
    fn from(entry: FfiRootEntry) -> Self {
        Self::new(entry.id, entry.hash, entry.subfiles, entry.size)
    }
}

/// the name a blob is read and written under
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiBlobName {
    /// the root index
    RootIndex,
    /// the index of an item
    ItemIndex {
        /// the item
        item: ItemId,
    },
    /// one of an item's files
    File {
        /// the item
        item: ItemId,
        /// the file
        name: FfiFileName,
    },
}

impl From<&BlobName> for FfiBlobName {
    fn from(name: &BlobName) -> Self {
        match name {
            BlobName::ItemIndex(item) => Self::ItemIndex { item: *item },
            BlobName::File(item, name) => Self::File {
                item: *item,
                name: FfiFileName::of(*item, name),
            },
            _ => Self::RootIndex,
        }
    }
}

/// the root index, which lists every item of the account
#[derive(Debug, uniffi::Object)]
pub struct FfiRootIndex(Mutex<RootIndex>);

impl FfiRootIndex {
    /// hold `index`
    pub(crate) fn wrap(index: RootIndex) -> Arc<Self> {
        Arc::new(Self(Mutex::new(index)))
    }

    fn lock(&self) -> MutexGuard<'_, RootIndex> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

#[uniffi::export]
impl FfiRootIndex {
    /// an index of `items`
    #[uniffi::constructor]
    pub fn create(items: Vec<FfiRootEntry>) -> Arc<Self> {
        Self::wrap(RootIndex::new(items.into_iter().map(Into::into)))
    }

    /// read a root index
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `bytes` are not one.
    #[uniffi::constructor]
    pub fn parse(bytes: Bytes) -> Result<Arc<Self>, FfiParseError> {
        RootIndex::parse(&bytes.0)
            .map(Self::wrap)
            .map_err(|error| parse_failure(&error))
    }

    /// the items, in the order of their ids
    pub fn items(&self) -> Vec<FfiRootEntry> {
        self.lock().items().iter().map(Into::into).collect()
    }

    /// the lines the core gives no meaning to
    pub fn other(&self) -> Vec<FfiIndexEntry> {
        self.lock().other().iter().map(Into::into).collect()
    }

    /// add or replace an item, returning the entry it replaced
    pub fn insert(&self, entry: FfiRootEntry) -> Option<FfiRootEntry> {
        self.lock().insert(entry.into()).as_ref().map(Into::into)
    }

    /// remove an item, returning its entry
    pub fn remove(&self, id: ItemId) -> Option<FfiRootEntry> {
        self.lock().remove(id).as_ref().map(Into::into)
    }

    /// the entry of item `id`, if the index lists it
    pub fn get(&self, id: ItemId) -> Option<FfiRootEntry> {
        self.lock().get(id).map(Into::into)
    }

    /// keep only the items of `ids`
    pub fn retain_ids(&self, ids: Vec<ItemId>) {
        let keep: std::collections::HashSet<ItemId> = ids.into_iter().collect();
        self.lock().retain(|entry| keep.contains(&entry.id));
    }
}

/// an item's index, which lists its files
#[derive(Debug, uniffi::Object)]
pub struct FfiItemIndex(Mutex<ItemIndex>);

impl FfiItemIndex {
    fn wrap(index: ItemIndex) -> Arc<Self> {
        Arc::new(Self(Mutex::new(index)))
    }

    fn lock(&self) -> MutexGuard<'_, ItemIndex> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

#[uniffi::export]
impl FfiItemIndex {
    /// an index of `files`
    #[uniffi::constructor]
    pub fn create(files: Vec<FfiItemFile>) -> Arc<Self> {
        Self::wrap(ItemIndex::new(files.iter().map(FfiItemFile::core)))
    }

    /// read the index of `item`
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `bytes` are not one.
    #[uniffi::constructor]
    pub fn parse(item: ItemId, bytes: Bytes) -> Result<Arc<Self>, FfiParseError> {
        ItemIndex::parse(item, &bytes.0)
            .map(Self::wrap)
            .map_err(|error| parse_failure(&error))
    }

    /// the files
    pub fn files(&self) -> Vec<FfiItemFile> {
        self.lock().files().iter().map(Into::into).collect()
    }

    /// the lines the core gives no meaning to
    pub fn other(&self) -> Vec<FfiIndexEntry> {
        self.lock().other().iter().map(Into::into).collect()
    }

    /// add or replace a file, returning the one it replaced
    pub fn insert(&self, file: FfiItemFile) -> Option<FfiItemFile> {
        self.lock().insert(file.core()).as_ref().map(Into::into)
    }
}

/// a blob hashed and waiting to be sent
#[derive(Debug, uniffi::Object)]
pub struct FfiStagedBlob(StagedBlob);

#[uniffi::export]
impl FfiStagedBlob {
    /// the hash it is stored under
    #[must_use]
    pub const fn hash(&self) -> FileHash {
        self.0.hash()
    }

    /// the number of bytes to send
    #[must_use]
    pub const fn size(&self) -> u64 {
        self.0.size()
    }

    /// the name it is written under
    pub fn name(&self) -> FfiBlobName {
        self.0.name().into()
    }

    /// the blob as a file of its item, or none for an index
    pub fn item_file(&self) -> Option<FfiItemFile> {
        self.0.item_file().as_ref().map(Into::into)
    }
}

/// a staged item index and the root entry that points at it
#[derive(Debug, uniffi::Record)]
pub struct FfiStagedIndex {
    /// the root entry
    pub entry: FfiRootEntry,
    /// the index
    pub blob: Arc<FfiStagedBlob>,
}

/// the result of moving the root
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiRootUpdate {
    /// the new root hash
    pub hash: FileHash,
    /// the new generation
    pub generation: Generation,
}

impl From<RootUpdate> for FfiRootUpdate {
    fn from(update: RootUpdate) -> Self {
        Self {
            hash: update.hash,
            generation: update.generation,
        }
    }
}

/// the protocol operations of a client
#[derive(Debug, uniffi::Object)]
pub struct FfiRawClient(Arc<FfiClient>);

impl FfiRawClient {
    fn client(&self) -> Result<Held, FfiError> {
        self.0.client::<FfiError>()
    }
}

/// a schema version from its number, 3 or 4
fn schema(version: u32) -> Result<SchemaVersion, FfiParseError> {
    SchemaVersion::try_from(version).map_err(|error| parse_failure(&error))
}

#[uniffi::export]
impl FfiClient {
    /// the protocol operations under this client
    #[must_use]
    pub fn raw(self: Arc<Self>) -> Arc<FfiRawClient> {
        Arc::new(FfiRawClient(self))
    }
}

#[uniffi::export]
impl FfiRawClient {
    /// use `session` from now on
    ///
    /// # Errors
    /// `FfiOtherDeviceError::OtherDevice` for a session of another device.
    pub fn set_session(&self, session: SessionToken) -> Result<(), FfiOtherDeviceError> {
        self.0.set_session(session)
    }

    /// read the root
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn root(&self) -> Result<FfiRootInfo, FfiError> {
        Ok(self.client()?.raw().root().await?.into())
    }

    /// read the root index at `hash`
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn root_index(&self, hash: FileHash) -> Result<Arc<FfiRootIndex>, FfiError> {
        Ok(FfiRootIndex::wrap(
            self.client()?.raw().root_index(hash).await?,
        ))
    }

    /// read an item's index
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn item_index(&self, item: FfiRef) -> Result<Arc<FfiItemIndex>, FfiError> {
        Ok(FfiItemIndex::wrap(
            self.client()?.raw().item_index(item.untyped()).await?,
        ))
    }

    /// move the root to `hash`, if its generation is still `generation`
    ///
    /// # Errors
    /// `FfiError::Account` with a generation conflict if another client wrote first.
    pub async fn put_root(
        &self,
        hash: FileHash,
        generation: Generation,
        notify: bool,
    ) -> Result<FfiRootUpdate, FfiError> {
        let broadcast = if notify {
            Broadcast::Notify
        } else {
            Broadcast::Silent
        };
        Ok(self
            .client()?
            .raw()
            .put_root(hash, generation, broadcast)
            .await?
            .into())
    }

    /// the bytes of an item's index
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn index_blob(&self, item: FfiRef) -> Result<Bytes, FfiError> {
        Ok(Bytes(self.client()?.raw().blob(item.untyped()).await?))
    }

    /// the bytes of a file
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn blob(&self, file: FfiItemFile) -> Result<Bytes, FfiError> {
        Ok(Bytes(self.client()?.raw().blob(&file.core()).await?))
    }

    /// read a file into the platform's store, returning its size, giving `listener` each
    /// step as it arrives
    ///
    /// # Errors
    /// `FfiError::Account` if the read failed.
    pub async fn download(
        &self,
        file: FfiItemFile,
        listener: Option<Arc<dyn FfiDownloadListener>>,
    ) -> Result<u64, FfiError> {
        let client = self.client()?;
        let file = file.core();
        let read = client
            .raw()
            .download_with_progress(&file, hearing_download(listener));
        Ok(read.await?)
    }

    /// the hashes of a body, as the platform computes them
    ///
    /// # Errors
    /// `FfiError::Account` if the platform could not read it.
    pub async fn hash_body(&self, body: FfiBody) -> Result<FfiBodyHashes, FfiError> {
        let client = self.client()?;
        let hashes = client
            .raw()
            .hash_body(rmapi::platform::Body::Given(&body))
            .await
            .map_err(given_failure)?;
        Ok(hashes.into())
    }

    /// send a body as file `name` of `item`, unless the account has it
    ///
    /// # Errors
    /// `FfiError::Account` if the upload failed.
    pub async fn send_body(
        &self,
        item: ItemId,
        name: FfiFileName,
        body: FfiBody,
        hashes: FfiBodyHashes,
    ) -> Result<(), FfiError> {
        let client = self.client()?;
        client
            .raw()
            .send_body(
                item,
                &name.core(item),
                rmapi::platform::Body::Given(&body),
                &hashes.into(),
            )
            .await
            .map_err(given_send)?;
        Ok(())
    }

    /// the files the account does not hold
    ///
    /// # Errors
    /// `FfiError::Account` if a check failed.
    pub async fn missing(&self, files: Vec<FfiItemFile>) -> Result<Vec<FfiItemFile>, FfiError> {
        let core: Vec<ItemFile> = files.iter().map(FfiItemFile::core).collect();
        let missing = self.client()?.raw().missing(&core).await?;
        Ok(missing.into_iter().map(Into::into).collect())
    }

    /// hash `bytes` as file `name` of `item`, to send with `upload`
    ///
    /// # Errors
    /// `FfiError` after a sign-out.
    pub fn stage_file(
        &self,
        item: ItemId,
        name: FfiFileName,
        bytes: Bytes,
    ) -> Result<Arc<FfiStagedBlob>, FfiError> {
        let staged = self
            .client()?
            .raw()
            .stage_file(item, name.core(item), bytes.0);
        Ok(Arc::new(FfiStagedBlob(staged)))
    }

    /// hash `text` as file `name` of `item`, which is cached once sent
    ///
    /// # Errors
    /// `FfiError` after a sign-out.
    pub fn stage_text(
        &self,
        item: ItemId,
        name: FfiFileName,
        text: String,
    ) -> Result<Arc<FfiStagedBlob>, FfiError> {
        let staged = self.client()?.raw().stage_text(item, name.core(item), text);
        Ok(Arc::new(FfiStagedBlob(staged)))
    }

    /// hash a root index, to send with `upload`
    ///
    /// # Errors
    /// `FfiError` after a sign-out.
    pub fn stage_root_index(
        &self,
        index: Arc<FfiRootIndex>,
    ) -> Result<Arc<FfiStagedBlob>, FfiError> {
        let staged = self.client()?.raw().stage_root_index(&index.lock());
        Ok(Arc::new(FfiStagedBlob(staged)))
    }

    /// hash an item's index in schema `version`, to send with `upload`
    ///
    /// # Errors
    /// `FfiError` after a sign-out, and the parse failure of an unknown version.
    pub fn stage_item_index(
        &self,
        item: ItemId,
        index: Arc<FfiItemIndex>,
        version: u32,
    ) -> Result<FfiStagedIndex, FfiError> {
        let version = schema(version).map_err(|error| {
            FfiError::from(rmapi::Error::Transport(TransportError::Failed {
                reason: error.to_string(),
            }))
        })?;
        let (entry, blob) = self
            .client()?
            .raw()
            .stage_item_index(item, &index.lock(), version);
        Ok(FfiStagedIndex {
            entry: (&entry).into(),
            blob: Arc::new(FfiStagedBlob(blob)),
        })
    }

    /// send one staged blob, unless the account holds it
    ///
    /// # Errors
    /// `FfiError::Account` if the upload failed.
    pub async fn upload_one(&self, staged: Arc<FfiStagedBlob>) -> Result<(), FfiError> {
        Ok(self.client()?.raw().upload(staged.0.clone()).await?)
    }

    /// send staged blobs the account does not hold
    ///
    /// # Errors
    /// `FfiError::Account` if an upload failed.
    pub async fn upload(&self, staged: Vec<Arc<FfiStagedBlob>>) -> Result<(), FfiError> {
        let blobs: Vec<StagedBlob> = staged.iter().map(|blob| blob.0.clone()).collect();
        Ok(self.client()?.raw().upload_many(blobs).await?)
    }

    /// hand a pdf or epub to the ingestion endpoint, which makes the document
    ///
    /// # Errors
    /// `FfiError::Account` if the upload failed.
    pub async fn ingest(
        &self,
        name: String,
        kind: FfiBodyKind,
        body: FfiBody,
    ) -> Result<FfiRef, FfiError> {
        let made = self
            .client()?
            .raw()
            .ingest(&name, kind.into(), rmapi::platform::Body::Given(&body))
            .await
            .map_err(given_send)?;
        Ok(FfiRef::typed(TypedRef::Document(made)))
    }

    /// have the ingestion endpoint make a folder
    ///
    /// # Errors
    /// `FfiError::Account` if the request failed.
    pub async fn ingest_folder(&self, name: String) -> Result<FfiRef, FfiError> {
        let made = self.client()?.raw().ingest_folder(&name).await?;
        Ok(FfiRef::typed(TypedRef::Folder(made)))
    }

    /// the text cache, as text to load later
    ///
    /// # Errors
    /// `FfiError` after a sign-out.
    pub fn dump_cache(&self) -> Result<String, FfiError> {
        Ok(self.client()?.raw().dump_cache())
    }

    /// load a dump into the text cache, returning whether it was one
    ///
    /// # Errors
    /// `FfiError` after a sign-out.
    pub fn load_cache(&self, dump: String) -> Result<bool, FfiError> {
        Ok(self.client()?.raw().load_cache(&dump))
    }

    /// empty the text cache
    ///
    /// # Errors
    /// `FfiError` after a sign-out.
    pub fn clear_cache(&self) -> Result<(), FfiError> {
        self.client()?.raw().clear_cache();
        Ok(())
    }
}

/// a failure of a body handed in as a file or bytes, which the store is never asked for
fn given_failure(failure: BodyFailure<TransportError>) -> rmapi::Error<TransportError> {
    match failure {
        BodyFailure::Platform(error) => rmapi::Error::Transport(error),
        BodyFailure::Unavailable(hash) => {
            rmapi::Error::Transport(TransportError::Unavailable { hash })
        }
        other => rmapi::Error::Transport(TransportError::Failed {
            reason: other.to_string(),
        }),
    }
}

/// a failed send of a body handed in as a file or bytes, which the store is never asked for
fn given_send(error: SendBodyError<TransportError>) -> rmapi::Error<TransportError> {
    match error {
        SendBodyError::Account(error) => error,
        SendBodyError::Unavailable(hash) => {
            rmapi::Error::Transport(TransportError::Unavailable { hash })
        }
        other => rmapi::Error::Transport(TransportError::Failed {
            reason: other.to_string(),
        }),
    }
}

/// how much of one file a download has read
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiDownloadProgress {
    /// the bytes read so far
    pub received: u64,
    /// the file's size, as the account's index gives it
    pub size: u64,
}

/// what hears a download's progress
#[uniffi::export(with_foreign)]
pub trait FfiDownloadListener: Send + Sync {
    /// the download has come this far
    fn on_progress(&self, progress: FfiDownloadProgress);
}

/// call `listener`, if there is one, with each step of a download
pub(crate) fn hearing_download(
    listener: Option<Arc<dyn FfiDownloadListener>>,
) -> impl FnMut(DownloadProgress) + Send {
    move |progress| {
        if let Some(listener) = &listener {
            listener.on_progress(FfiDownloadProgress {
                received: progress.received,
                size: progress.size,
            });
        }
    }
}
