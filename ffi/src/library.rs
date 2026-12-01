//! the offline library: handles by id, sync, saving and sign-out
//!
//! The host holds no handle of the core's: it names an item by its id, and each call finds
//! the item, acts on it, and hands back what it is now as a kind 3 buffer. A call on an item
//! the library no longer holds fails as a stale handle of the core's would.

use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use rmapi::files::page::Page;
use rmapi::files::template::PageSize;
use rmapi::library::{
    ContentError, Document, DocumentPage, Entry, EntryFile, Folder, Handles as _, HighlightSource,
    Library, LibraryOptions, LibraryVersion, NotHeld, PageHighlight, Place as _, SyncOptions,
    Template,
};
use rmapi::{DocumentBody, ItemId, PageId};

use crate::bytes::Bytes;
use crate::client::{
    CoreClient, CoreLibrary, DocumentOptionParts, FfiClient, FfiDocumentBody, FfiDocumentOptions,
    FfiStoredBody,
};
use crate::files::{
    FfiBodyKind, FfiContent, FfiContentField, FfiDeviceModel, FfiDocumentContent, FfiFolderContent,
    FfiPagePosition, FfiTemplate, content_field,
};
use crate::ids::FfiItemKind;
use crate::library_error::{
    FfiConflictError, FfiContentError, FfiDefinitionError, FfiDrawingError, FfiFetchError,
    FfiFileError, FfiLibraryBodyError, FfiLibraryCreateError, FfiLibraryExportError,
    FfiLibraryMoveError, FfiLibraryOpenPageError, FfiLibraryPageError, FfiLibraryRestoreError,
    FfiLoadError, FfiNotHeldError, FfiPlatformError, FfiPurgeError, FfiSignOutError,
    FfiStoreBodyError, FfiSyncError, FfiUntilSentError, SignedOutError,
};
use crate::library_sync::{
    FfiEditableFile, FfiFileConflict, FfiLibraryVersion, FfiRootBackup, FfiSyncListener,
    FfiSyncOutcome, FfiSyncStatus, hearing,
};
use crate::page::FfiRectangle;
use crate::page::{FfiPage, PageHolder};
use crate::platform::{FfiPlatform, ForeignPlatform, TransportError};
use crate::raw::{FfiDownloadListener, hearing_download};
use crate::template::{FfiLayoutError, FfiPageTemplate};
use crate::views::TemplateMarks;
use crate::views::{LibraryChanges, LibraryItems};

/// the handles of a library held in an `Arc`
type Shared = Arc<CoreLibrary>;

/// the core's failed load of a library
type CoreLoadFailed = rmapi::library::LoadFailed<ForeignPlatform>;

/// the choices made when a library is loaded
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiLibraryOptions {
    /// whether a sync fetches each document's pages ahead of their first read
    pub fetch_pages: bool,
}

/// the default choices of a library
#[uniffi::export]
#[must_use]
pub fn default_library_options() -> FfiLibraryOptions {
    FfiLibraryOptions {
        fetch_pages: LibraryOptions::default().fetch_pages,
    }
}

/// where items sit that can hold others: the root, the trash or a folder
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiPlace {
    /// the top level
    Root,
    /// the trash
    Trash,
    /// a folder
    Folder {
        /// its id
        id: ItemId,
    },
}

/// a document's body, read
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiBodyBytes {
    /// what kind it is
    pub kind: FfiBodyKind,
    /// its bytes
    pub bytes: Bytes,
}

/// which page of a document a call is on
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiPageAt {
    /// the page of this id
    Id {
        /// the id
        id: PageId,
    },
    /// the page at this place, of a document that lists no page ids
    Index {
        /// the place, counting from zero
        index: u32,
    },
}

/// a page of a document as the library handed it out
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiDocumentPage {
    /// the id, or `None` for a page of a document that lists no page ids
    pub id: Option<PageId>,
    /// the place in the page order, counting from zero
    pub index: u32,
    /// the page of the document's PDF or EPUB that the page shows, or `None` for a page of
    /// its own
    pub source_page: Option<u32>,
}

impl<R> From<&DocumentPage<R>> for FfiDocumentPage {
    fn from(page: &DocumentPage<R>) -> Self {
        Self {
            id: page.id(),
            index: page.index(),
            source_page: page.source_page(),
        }
    }
}

/// a page of a document, with the document as the call left it
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiPageOf {
    /// the page
    pub page: FfiDocumentPage,
    /// the document, as a buffer of one item
    pub document: LibraryItems,
}

/// the file a highlight of a page is from
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiHighlightSource {
    /// the page's `.rm` file, its rectangles placed as the page's points are
    Page,
    /// the `.highlights` file older firmware wrote
    Highlights,
}

/// a highlighted passage of a page
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiPageHighlight {
    /// the highlighted text
    pub text: String,
    /// the color code
    pub color: u32,
    /// the character offset into the page's text, if known
    pub start: Option<u32>,
    /// the number of characters highlighted, if known
    pub length: Option<u32>,
    /// the rectangles it covers
    pub rectangles: Vec<FfiRectangle>,
    /// the file it is from
    pub source: FfiHighlightSource,
}

impl From<PageHighlight> for FfiPageHighlight {
    fn from(highlight: PageHighlight) -> Self {
        Self {
            text: highlight.text,
            color: highlight.color.code(),
            start: highlight.start,
            length: highlight.length,
            rectangles: highlight
                .rectangles
                .iter()
                .map(|rectangle| FfiRectangle {
                    x: rectangle.x,
                    y: rectangle.y,
                    width: rectangle.width,
                    height: rectangle.height,
                })
                .collect(),
            source: match highlight.source {
                HighlightSource::Highlights => FfiHighlightSource::Highlights,
                // a source a newer core added reads as the page's own
                _ => FfiHighlightSource::Page,
            },
        }
    }
}

/// an offline library of an account, which the client it was loaded with holds
#[derive(uniffi::Object)]
pub struct FfiLibrary {
    client: Arc<FfiClient>,
}

impl std::fmt::Debug for FfiLibrary {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("FfiLibrary")
    }
}

/// the buffer of `items` as `library` holds them now
fn items(library: &Shared, items: &[Entry<Shared>]) -> LibraryItems {
    LibraryItems(rmapi::views::library::encode_items(
        library.version(),
        items,
    ))
}

/// the buffer of one document
fn document_items(library: &Shared, document: Document<Shared>) -> LibraryItems {
    items(library, &[Entry::Document(document)])
}

/// the failure of a call on a page its document does not list
fn page_not_found(id: ItemId, page: PageId) -> FfiContentError {
    ContentError::<TransportError>::PageNotFound { id, page }.into()
}

/// the failure of a call on a place past the pages of a document that lists no page ids
fn no_page_at(id: ItemId, index: u32) -> FfiContentError {
    FfiContentError::Edit {
        error: None,
        description: format!("document {id} has no page at {index}"),
    }
}

/// the page record and the document of `page`, as the call left them
fn page_of(library: &Shared, page: &DocumentPage<Shared>) -> FfiPageOf {
    FfiPageOf {
        page: page.into(),
        document: document_items(library, page.document().clone()),
    }
}

/// the file `name` of `entry`, spelled as the host spells it
fn entry_file<'entry>(
    entry: &'entry Entry<Shared>,
    id: ItemId,
    name: &str,
) -> Result<EntryFile<'entry, Shared>, FfiFileError> {
    let wanted = rmapi::files::FileName::parse(id, name);
    entry
        .file(&wanted)
        .ok_or_else(|| FfiFileError::from(NotHeld(id)))
}

impl FfiLibrary {
    /// the library, or the family's failure after it signed out
    fn library<E: SignedOutError>(&self) -> Result<Shared, E> {
        self.client.library().ok_or_else(E::signed_out)
    }

    /// the document `id` of `library`
    fn held_document(library: &Shared, id: ItemId) -> Result<Document<Shared>, NotHeld> {
        library.document(id).ok_or(NotHeld(id))
    }

    /// the entry `id` of `library`
    fn held_entry(library: &Shared, id: ItemId) -> Result<Entry<Shared>, NotHeld> {
        library.entry(id).ok_or(NotHeld(id))
    }

    /// the folder `id` of `library`
    fn held_folder(library: &Shared, id: ItemId) -> Result<Folder<Shared>, NotHeld> {
        library.folder(id).ok_or(NotHeld(id))
    }

    /// the template `id` of `library`
    fn held_template(library: &Shared, id: ItemId) -> Result<Template<Shared>, NotHeld> {
        library.template(id).ok_or(NotHeld(id))
    }

    /// the page `at` of the document `id`, if the document lists it
    async fn page(
        library: &Shared,
        id: ItemId,
        at: FfiPageAt,
    ) -> Result<DocumentPage<Shared>, FfiContentError> {
        let document = Self::held_document(library, id)?;
        match at {
            FfiPageAt::Id { id: page } => document
                .page(page)
                .await?
                .ok_or_else(|| page_not_found(id, page)),
            FfiPageAt::Index { index } => document
                .pages()
                .await?
                .nth(usize::try_from(index).unwrap_or(usize::MAX))
                .ok_or_else(|| no_page_at(id, index)),
        }
    }
}

#[uniffi::export]
impl FfiLibrary {
    /// rebuild the library of `client` from what it saved, moving the client into it
    ///
    /// A client already loaded into a library gives that library.
    ///
    /// # Errors
    /// `FfiLoadError` if the saved state cannot be read, which leaves the client on its own.
    #[uniffi::constructor]
    pub async fn load(
        client: Arc<FfiClient>,
        options: FfiLibraryOptions,
    ) -> Result<Arc<Self>, FfiLoadError> {
        if client.library().is_some() {
            return Ok(Arc::new(Self { client }));
        }
        if client.is_signed_out() {
            return Err(FfiLoadError::signed_out());
        }
        let core = client.take_client().ok_or_else(FfiLoadError::in_use)?;
        let chosen = LibraryOptions {
            fetch_pages: options.fetch_pages,
        };
        let loaded = Library::load(Arc::clone(&core), &chosen).await;
        held_library(client, core, loaded)
    }

    /// the library's current version
    ///
    /// # Errors
    /// `SignedOut`.
    pub fn version(&self) -> Result<FfiLibraryVersion, FfiNotHeldError> {
        Ok(self.library::<FfiNotHeldError>()?.version().into())
    }

    /// wait until the version is past `since`, and return it
    ///
    /// # Errors
    /// `SignedOut`.
    pub async fn wait_for_change(
        &self,
        since: FfiLibraryVersion,
    ) -> Result<FfiLibraryVersion, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        Ok(library.wait_for_change(since.into()).await.into())
    }

    /// every item as it is now
    ///
    /// # Errors
    /// `SignedOut`.
    pub fn entries(&self) -> Result<LibraryItems, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        Ok(LibraryItems(rmapi::views::library::encode_tree(
            &library.entries(),
        )))
    }

    /// the item `id` as it is now, or `None` if the library holds none
    ///
    /// # Errors
    /// `SignedOut`.
    pub fn entry(&self, id: ItemId) -> Result<Option<LibraryItems>, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        Ok(library.entry(id).map(|entry| items(&library, &[entry])))
    }

    /// item `id`'s `.content` as the account last listed it, if it has one
    ///
    /// # Errors
    /// `NotHeld` for an item the library does not hold, and `SignedOut`.
    pub fn account_content(&self, id: ItemId) -> Result<Option<FfiContent>, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        let entry = Self::held_entry(&library, id)?;
        Ok(entry.account_content().cloned().map(FfiContent::from))
    }

    /// the changes after `version`, or `None` if the library no longer remembers it
    ///
    /// # Errors
    /// `SignedOut`.
    pub fn changes_since(
        &self,
        version: FfiLibraryVersion,
    ) -> Result<Option<LibraryChanges>, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        Ok(library
            .changes_since(LibraryVersion::from(version))
            .map(|changes| LibraryChanges(rmapi::views::library::encode_delta(&changes))))
    }

    /// the items directly inside `place`
    ///
    /// # Errors
    /// `NotHeld` for a folder the library does not hold.
    pub fn children(&self, place: FfiPlace) -> Result<LibraryItems, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        let children: Vec<_> = match place {
            FfiPlace::Root => library.root().children().collect(),
            FfiPlace::Trash => library.trash().children().collect(),
            FfiPlace::Folder { id } => Self::held_folder(&library, id)?.children().collect(),
        };
        Ok(items(&library, &children))
    }

    /// the topmost items under neither the root nor the trash
    ///
    /// # Errors
    /// `SignedOut`.
    pub fn stray(&self) -> Result<LibraryItems, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        let children: Vec<_> = library.stray().children().collect();
        Ok(items(&library, &children))
    }

    /// create a folder named `name` in `place`
    ///
    /// # Errors
    /// `NotHeld` for a folder the library does not hold.
    pub fn create_folder(
        &self,
        place: FfiPlace,
        name: String,
    ) -> Result<LibraryItems, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        let folder = match place {
            FfiPlace::Root => library.root().create_folder(&name),
            FfiPlace::Trash => library.trash().create_folder(&name),
            FfiPlace::Folder { id } => Self::held_folder(&library, id)?.create_folder(&name),
        };
        Ok(items(&library, &[Entry::Folder(folder)]))
    }

    /// rename item `id`
    ///
    /// # Errors
    /// `NotHeld`.
    pub fn rename(&self, id: ItemId, name: String) -> Result<LibraryItems, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        let entry = Self::held_entry(&library, id)?.rename(&name)?;
        Ok(items(&library, &[entry]))
    }

    /// move item `id` to `place`
    ///
    /// # Errors
    /// `FfiLibraryMoveError`.
    pub fn move_to(
        &self,
        id: ItemId,
        place: FfiPlace,
    ) -> Result<LibraryItems, FfiLibraryMoveError> {
        let library = self.library::<FfiLibraryMoveError>()?;
        let entry = Self::held_entry(&library, id)?;
        let moved = match place {
            FfiPlace::Root => entry.move_to(library.root())?,
            FfiPlace::Trash => entry.move_to(library.trash())?,
            FfiPlace::Folder { id: folder } => {
                entry.move_to(Self::held_folder(&library, folder)?)?
            }
        };
        Ok(items(&library, &[moved]))
    }

    /// move item `id` to the trash
    ///
    /// # Errors
    /// `NotHeld`.
    pub fn trash(&self, id: ItemId) -> Result<LibraryItems, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        let entry = Self::held_entry(&library, id)?.trash()?;
        Ok(items(&library, &[entry]))
    }

    /// move item `id` out of the trash, to the root or into `folder`
    ///
    /// # Errors
    /// `FfiLibraryRestoreError`.
    pub fn restore(
        &self,
        id: ItemId,
        folder: Option<ItemId>,
    ) -> Result<LibraryItems, FfiLibraryRestoreError> {
        let library = self.library::<FfiLibraryRestoreError>()?;
        let entry = Self::held_entry(&library, id)?;
        let restored = match folder {
            Some(folder) => entry.restore_into(&Self::held_folder(&library, folder)?)?,
            None => entry.restore()?,
        };
        Ok(items(&library, &[restored]))
    }

    /// star or unstar item `id`
    ///
    /// # Errors
    /// `NotHeld`.
    pub fn star(&self, id: ItemId, starred: bool) -> Result<LibraryItems, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        let entry = Self::held_entry(&library, id)?.star(starred)?;
        Ok(items(&library, &[entry]))
    }

    /// add the tag `name` to document or folder `id`, or remove it
    ///
    /// # Errors
    /// `FfiContentError`, with `WrongContent` for a template, which has no tags.
    pub async fn tag(
        &self,
        id: ItemId,
        name: String,
        add: bool,
    ) -> Result<LibraryItems, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let tagged = match Self::held_entry(&library, id)? {
            Entry::Document(document) if add => Entry::Document(document.add_tag(&name).await?),
            Entry::Document(document) => Entry::Document(document.remove_tag(&name).await?),
            Entry::Folder(folder) if add => Entry::Folder(folder.add_tag(&name).await?),
            Entry::Folder(folder) => Entry::Folder(folder.remove_tag(&name).await?),
            _ => {
                return Err(FfiContentError::WrongContent {
                    id,
                    kind: FfiItemKind::Template,
                    description: format!("template {id} has no tags"),
                });
            }
        };
        Ok(items(&library, &[tagged]))
    }

    /// purge item `id`
    ///
    /// # Errors
    /// `NotHeld`.
    pub fn purge(&self, id: ItemId) -> Result<(), FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        Ok(Self::held_entry(&library, id)?.purge()?)
    }

    /// purge item `id` with everything inside it, and return the ids queued to purge
    ///
    /// # Errors
    /// `NotHeld`.
    pub fn purge_all(&self, id: ItemId) -> Result<Vec<ItemId>, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        Ok(Self::held_entry(&library, id)?.purge_all()?.collect())
    }

    /// purge everything in the trash, and return the ids queued to purge
    ///
    /// # Errors
    /// `SignedOut`.
    pub fn purge_trash(&self) -> Result<Vec<ItemId>, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        Ok(library.trash().purge().collect())
    }

    /// purge exactly the items `ids`, each in the trash or in a folder there, and not what is
    /// inside them, queued at once so the next sync sends them together
    ///
    /// # Errors
    /// `FfiPurgeError`, with `NotHeld` or `NotInTrash` for an id that is not in the trash;
    /// nothing is purged then.
    pub fn purge_trash_items(&self, ids: Vec<ItemId>) -> Result<(), FfiPurgeError> {
        let library = self.library::<FfiPurgeError>()?;
        Ok(library.trash().purge_items(&ids)?)
    }

    /// the size in bytes of item `id`'s files that the store holds
    ///
    /// # Errors
    /// `FfiFileError`.
    pub async fn local_size_bytes(&self, id: ItemId) -> Result<u64, FfiFileError> {
        let library = self.library::<FfiFileError>()?;
        let entry = library.entry(id).ok_or_else(|| FfiFileError::NotHeld {
            description: NotHeld(id).to_string(),
            id,
        })?;
        Ok(entry.local_size_bytes().await?)
    }

    /// the bytes of item `id`'s file named `name`, as the account has it
    ///
    /// # Errors
    /// `NotHeld` also when the item no longer lists the file.
    pub async fn file_bytes(&self, id: ItemId, name: String) -> Result<Bytes, FfiFileError> {
        let library = self.library::<FfiFileError>()?;
        let entry = Self::held_entry(&library, id)?;
        Ok(Bytes(entry_file(&entry, id, &name)?.bytes().await?))
    }

    /// whether the platform's store holds item `id`'s file named `name`
    ///
    /// # Errors
    /// `NotHeld` also when the item no longer lists the file.
    pub async fn is_stored(&self, id: ItemId, name: String) -> Result<bool, FfiFileError> {
        let library = self.library::<FfiFileError>()?;
        let entry = Self::held_entry(&library, id)?;
        Ok(entry_file(&entry, id, &name)?.is_stored().await?)
    }

    /// fetch item `id`'s file named `name` into the platform's store, unless it holds it,
    /// giving `listener` each step as it arrives, or once at its whole size
    ///
    /// # Errors
    /// `NotHeld` also when the item no longer lists the file.
    pub async fn store_file(
        &self,
        id: ItemId,
        name: String,
        listener: Option<Arc<dyn FfiDownloadListener>>,
    ) -> Result<(), FfiFileError> {
        let library = self.library::<FfiFileError>()?;
        let entry = Self::held_entry(&library, id)?;
        let file = entry_file(&entry, id, &name)?;
        Ok(file.store_with_progress(hearing_download(listener)).await?)
    }

    /// fetch each file the account lists for item `id` into the platform's store, unless it
    /// holds it
    ///
    /// # Errors
    /// `FfiFileError`, for the first file that failed.
    pub async fn store_files(&self, id: ItemId) -> Result<(), FfiFileError> {
        let library = self.library::<FfiFileError>()?;
        Ok(Self::held_entry(&library, id)?.store_files().await?)
    }

    /// item `id`'s tags as the account last listed them
    ///
    /// # Errors
    /// `NotHeld`.
    pub fn account_tags(&self, id: ItemId) -> Result<Vec<String>, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        let entry = Self::held_entry(&library, id)?;
        Ok(entry.account_tags().map(str::to_owned).collect())
    }

    /// everything inside item `id`, through folders, each once
    ///
    /// # Errors
    /// `NotHeld`.
    pub fn descendants(&self, id: ItemId) -> Result<LibraryItems, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        let inside: Vec<_> = Self::held_entry(&library, id)?.descendants().collect();
        Ok(items(&library, &inside))
    }

    /// everything in the trash, folders and what is inside them
    ///
    /// # Errors
    /// `SignedOut`.
    pub fn trash_all(&self) -> Result<LibraryItems, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        let all: Vec<_> = library.trash().all().collect();
        Ok(items(&library, &all))
    }

    /// what `template` draws on a screen `width` by `height` pixels, on a page `page_height`
    /// tall, as a template buffer
    ///
    /// # Errors
    /// `FfiDrawingError`, with `Layout` if `PageSize` refuses the size, `NotHeld` for a template
    /// item the library does not hold, and `OnTablet` for a template only the tablet has.
    pub async fn template_drawing(
        &self,
        template: FfiPageTemplate,
        width: f32,
        height: f32,
        page_height: f32,
    ) -> Result<TemplateMarks, FfiDrawingError> {
        let library = self.library::<FfiDrawingError>()?;
        let size = PageSize::new(width, height)
            .and_then(|size| size.scrolled(page_height))
            .map_err(|error| FfiDrawingError::Layout {
                error: FfiLayoutError::PageSize {
                    description: crate::error::report(&error),
                },
                description: crate::error::report(&error),
            })?;
        let drawing = library.template_drawing(&template.into(), size).await?;
        Ok(TemplateMarks(rmapi::views::template::encode(&drawing)))
    }

    /// document `id`'s body of `kind`, or of its own type when `None`
    ///
    /// # Errors
    /// `FfiLibraryBodyError`.
    pub async fn body(
        &self,
        id: ItemId,
        kind: Option<FfiBodyKind>,
    ) -> Result<FfiBodyBytes, FfiLibraryBodyError> {
        let library = self.library::<FfiLibraryBodyError>()?;
        let document = library
            .document(id)
            .ok_or_else(|| FfiLibraryBodyError::NotHeld {
                description: NotHeld(id).to_string(),
                id,
            })?;
        let (kind, bytes) = document.body(kind.map(Into::into)).await?;
        Ok(FfiBodyBytes {
            kind: kind.into(),
            bytes: Bytes(bytes),
        })
    }

    /// fetch document `id`'s body into the store, and return its hash, kind and size, giving
    /// `listener` each step as it arrives, or once at its whole size
    ///
    /// # Errors
    /// `FfiStoreBodyError`.
    pub async fn store_body(
        &self,
        id: ItemId,
        kind: Option<FfiBodyKind>,
        listener: Option<Arc<dyn FfiDownloadListener>>,
    ) -> Result<Arc<FfiStoredBody>, FfiStoreBodyError> {
        let library = self.library::<FfiStoreBodyError>()?;
        let document = library
            .document(id)
            .ok_or_else(|| FfiStoreBodyError::NotHeld {
                description: NotHeld(id).to_string(),
                id,
            })?;
        let stored = document
            .store_body_with_progress(kind.map(Into::into), hearing_download(listener))
            .await?;
        Ok(Arc::new(FfiStoredBody(stored)))
    }

    /// create a pdf or epub document named `name` in `place` from `body`
    ///
    /// # Errors
    /// `FfiLibraryCreateError`.
    pub async fn create_document(
        &self,
        place: FfiPlace,
        name: String,
        body: FfiDocumentBody,
        options: FfiDocumentOptions,
    ) -> Result<LibraryItems, FfiLibraryCreateError> {
        let library = self.library::<FfiLibraryCreateError>()?;
        let parts =
            DocumentOptionParts::read(&options).map_err(|error| FfiLibraryCreateError::Body {
                reason: error.to_string(),
                failure: 0,
                description: error.to_string(),
            })?;
        let core = parts.core();
        let body = match &body {
            FfiDocumentBody::Stored { body } => DocumentBody::Stored(body.0),
            FfiDocumentBody::Given { body, kind } => DocumentBody::Given {
                body,
                kind: (*kind).into(),
            },
        };
        let document = match place {
            FfiPlace::Root => library.root().create_document(&name, body, &core).await?,
            FfiPlace::Trash => library.trash().create_document(&name, body, &core).await?,
            FfiPlace::Folder { id } => {
                Self::held_folder(&library, id)?
                    .create_document(&name, body, &core)
                    .await?
            }
        };
        Ok(items(&library, &[Entry::Document(document)]))
    }

    /// create a template of `definition` in `place`, named as the definition names itself
    ///
    /// # Errors
    /// `FfiLibraryCreateError::NotHeld` for a folder the library does not hold, and
    /// `FfiLibraryCreateError::Store` if the store could not keep the definition.
    pub async fn create_template(
        &self,
        place: FfiPlace,
        definition: Arc<FfiTemplate>,
    ) -> Result<LibraryItems, FfiLibraryCreateError> {
        let library = self.library::<FfiLibraryCreateError>()?;
        let definition = definition.get();
        let made = match place {
            FfiPlace::Root => library.root().create_template(&definition).await,
            FfiPlace::Trash => library.trash().create_template(&definition).await,
            FfiPlace::Folder { id } => {
                Self::held_folder(&library, id)?
                    .create_template(&definition)
                    .await
            }
        };
        let template = made.map_err(|error| FfiLibraryCreateError::Store {
            description: crate::error::report(&error),
            reason: error.reason(),
            failure: error.failure(),
        })?;
        Ok(items(&library, &[Entry::Template(template)]))
    }

    /// template `id`'s definition, its `.template`, with the edits not yet sent
    ///
    /// # Errors
    /// `FfiDefinitionError`.
    pub async fn definition(&self, id: ItemId) -> Result<Arc<FfiTemplate>, FfiDefinitionError> {
        let library = self.library::<FfiDefinitionError>()?;
        let definition = Self::held_template(&library, id)?.definition().await?;
        Ok(FfiTemplate::wrap(definition))
    }

    /// queue the edits made to `definition` as edits of template `id`'s definition, or `None`
    /// while a push, pull or another put holds `definition`
    ///
    /// # Errors
    /// `FfiDefinitionError`.
    pub async fn put_definition(
        &self,
        id: ItemId,
        definition: Arc<FfiTemplate>,
    ) -> Result<Option<LibraryItems>, FfiDefinitionError> {
        let library = self.library::<FfiDefinitionError>()?;
        let Some(mut taken) = definition.take() else {
            return Ok(None);
        };
        let Some(mut edited) = taken.file().cloned() else {
            return Ok(None);
        };
        let template = Self::held_template(&library, id)?
            .put_definition(&mut edited)
            .await;
        if let Some(file) = taken.file_mut() {
            *file = edited;
        }
        Ok(Some(items(&library, &[Entry::Template(template?)])))
    }

    /// set one field of document `id`'s `.content`
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn set_field(
        &self,
        id: ItemId,
        field: FfiContentField,
    ) -> Result<LibraryItems, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let document = Self::held_document(&library, id)?
            .set_field(&content_field(&field))
            .await?;
        Ok(items(&library, &[Entry::Document(document)]))
    }

    /// document `id`'s `.content` with the edits not yet sent
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn document_content(
        &self,
        id: ItemId,
    ) -> Result<Arc<FfiDocumentContent>, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let content = Self::held_document(&library, id)?.content().await?;
        Ok(FfiDocumentContent::wrap(content.into_owned()))
    }

    /// folder `id`'s `.content` with the edits not yet sent
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn folder_content(
        &self,
        id: ItemId,
    ) -> Result<Arc<FfiFolderContent>, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let content = Self::held_folder(&library, id)?.content().await?;
        Ok(FfiFolderContent::wrap(content.into_owned()))
    }

    /// document `id`'s pages in order
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn pages(&self, id: ItemId) -> Result<Vec<FfiDocumentPage>, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let pages = Self::held_document(&library, id)?.pages().await?;
        Ok(pages.map(|page| (&page).into()).collect())
    }

    /// the number of pages `pages` hands out for document `id`, with the edits not yet sent
    ///
    /// # Errors
    /// `NotHeld`.
    pub fn page_count(&self, id: ItemId) -> Result<u32, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        Ok(Self::held_document(&library, id)?.page_count())
    }

    /// whether document `id` is an EPUB the tablet never laid out, which lists no page ids
    ///
    /// # Errors
    /// `NotHeld`.
    pub fn needs_page_ids(&self, id: ItemId) -> Result<bool, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        Ok(Self::held_document(&library, id)?.needs_page_ids())
    }

    /// the kinds of body document `id` has, the EPUB first and then the PDF, as the account lists
    /// them
    ///
    /// # Errors
    /// `NotHeld`.
    pub fn bodies(&self, id: ItemId) -> Result<Vec<FfiBodyKind>, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        Ok(Self::held_document(&library, id)?
            .bodies()
            .map(Into::into)
            .collect())
    }

    /// give EPUB `id`, if it lists no page ids, `count` of them
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn give_page_ids(
        &self,
        id: ItemId,
        count: u32,
    ) -> Result<LibraryItems, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let given = Self::held_document(&library, id)?
            .give_page_ids(count)
            .await?;
        Ok(document_items(&library, given))
    }

    /// document `id` as a zip of its files, with the edits not yet sent
    ///
    /// # Errors
    /// `FfiLibraryExportError`.
    pub async fn archive(&self, id: ItemId) -> Result<Bytes, FfiLibraryExportError> {
        let library = self.library::<FfiLibraryExportError>()?;
        let sink = std::io::Cursor::new(Vec::new());
        let written = Self::held_document(&library, id)?.archive(sink).await?;
        Ok(Bytes(written.into_inner().into()))
    }

    /// document `id` as the zip `archive` makes, handed out a file at a time as it is read
    ///
    /// # Errors
    /// `FfiLibraryExportError`.
    pub async fn archive_chunks(
        &self,
        id: ItemId,
    ) -> Result<Arc<FfiArchiveChunks>, FfiLibraryExportError> {
        let library = self.library::<FfiLibraryExportError>()?;
        let chunks = Self::held_document(&library, id)?.archive_chunks().await?;
        Ok(Arc::new(FfiArchiveChunks(async_lock::Mutex::new(chunks))))
    }

    /// the page document `id`'s reader was last on, if the document still lists it
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn last_opened_page(
        &self,
        id: ItemId,
    ) -> Result<Option<FfiDocumentPage>, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let page = Self::held_document(&library, id)?
            .last_opened_page()
            .await?;
        Ok(page.as_ref().map(Into::into))
    }

    /// set the page document `id`'s reader was last on by its index, first giving an EPUB
    /// without a PDF or `cPages` page ids up to it
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn set_last_opened_index(
        &self,
        id: ItemId,
        index: u32,
    ) -> Result<LibraryItems, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let set = Self::held_document(&library, id)?
            .set_last_opened_index(index)
            .await?;
        Ok(document_items(&library, set))
    }

    /// set the page ids of document `id`, which has no `cPages`, to `pages`
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn set_pages(
        &self,
        id: ItemId,
        pages: Vec<PageId>,
    ) -> Result<LibraryItems, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let set = Self::held_document(&library, id)?.set_pages(&pages).await?;
        Ok(document_items(&library, set))
    }

    /// set the page ids of EPUB `id` to `count`
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn set_page_count(
        &self,
        id: ItemId,
        count: u32,
    ) -> Result<LibraryItems, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let set = Self::held_document(&library, id)?
            .set_page_count(count)
            .await?;
        Ok(document_items(&library, set))
    }

    /// add a blank page to document `id`, at `position` or right after `after`
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn add_page(
        &self,
        id: ItemId,
        position: FfiPagePosition,
        after: Option<FfiPageAt>,
    ) -> Result<FfiPageOf, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let added = match after {
            Some(after) => {
                Self::page(&library, id, after)
                    .await?
                    .add_page_after()
                    .await?
            }
            None => {
                Self::held_document(&library, id)?
                    .add_page(position.into())
                    .await?
            }
        };
        Ok(page_of(&library, &added))
    }

    /// move page `page` of document `id` to `position`, or right after `after`
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn move_page(
        &self,
        id: ItemId,
        page: FfiPageAt,
        position: FfiPagePosition,
        after: Option<FfiPageAt>,
    ) -> Result<FfiPageOf, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let moving = Self::page(&library, id, page).await?;
        let moved = match after {
            Some(after) => {
                let after = Self::page(&library, id, after).await?;
                moving.move_after(&after).await?
            }
            None => moving.move_to(position.into()).await?,
        };
        Ok(page_of(&library, &moved))
    }

    /// delete page `page` of document `id`, which succeeds again for a page already deleted
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn delete_page(
        &self,
        id: ItemId,
        page: FfiPageAt,
    ) -> Result<LibraryItems, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let document = Self::held_document(&library, id)?;
        let deleting = match page {
            FfiPageAt::Id { id: page } => document.page(page).await?,
            FfiPageAt::Index { .. } => Some(Self::page(&library, id, page).await?),
        };
        let Some(deleting) = deleting else {
            return Ok(document_items(&library, document));
        };
        Ok(document_items(&library, deleting.delete().await?))
    }

    /// the tags of page `page` of document `id`, with the edits not yet sent
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn page_tags(
        &self,
        id: ItemId,
        page: FfiPageAt,
    ) -> Result<Vec<String>, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let tagged = Self::page(&library, id, page).await?;
        Ok(tagged.tags().map(str::to_owned).collect())
    }

    /// add the tag `name` to page `page` of document `id`, or remove it
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn tag_page(
        &self,
        id: ItemId,
        page: FfiPageAt,
        name: String,
        add: bool,
    ) -> Result<FfiPageOf, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let tagging = Self::page(&library, id, page).await?;
        let tagged = if add {
            tagging.add_tag(&name).await?
        } else {
            tagging.remove_tag(&name).await?
        };
        Ok(page_of(&library, &tagged))
    }

    /// set page `page` as the one document `id`'s reader was last on
    ///
    /// # Errors
    /// `FfiContentError`.
    pub async fn set_last_opened(
        &self,
        id: ItemId,
        page: FfiPageAt,
    ) -> Result<FfiPageOf, FfiContentError> {
        let library = self.library::<FfiContentError>()?;
        let set = Self::page(&library, id, page)
            .await?
            .set_last_opened()
            .await?;
        Ok(page_of(&library, &set))
    }

    /// page `page` of document `id` with the edits not yet sent, or `None` if nothing is drawn
    ///
    /// # Errors
    /// `FfiLibraryPageError`.
    pub async fn read_page(
        &self,
        id: ItemId,
        page: FfiPageAt,
    ) -> Result<Option<Arc<FfiPage>>, FfiLibraryPageError> {
        let library = self.library::<FfiLibraryPageError>()?;
        let reading = Self::page(&library, id, page).await?;
        let read: Option<Page> = reading.read().await?;
        Ok(read.map(|read| FfiPage::holding(PageHolder::Plain(read))))
    }

    /// the highlights of page `page` of document `id`: those its `.rm` file holds with the
    /// edits not yet sent, then those of its `.highlights` file
    ///
    /// # Errors
    /// `FfiLibraryPageError`.
    pub async fn page_highlights(
        &self,
        id: ItemId,
        page: FfiPageAt,
    ) -> Result<Vec<FfiPageHighlight>, FfiLibraryPageError> {
        let library = self.library::<FfiLibraryPageError>()?;
        let reading = Self::page(&library, id, page).await?;
        let highlights = reading.highlights().await?;
        Ok(highlights.into_iter().map(Into::into).collect())
    }

    /// the template page `page` of document `id` is drawn over, or `None` if none this core
    /// knows is named
    ///
    /// # Errors
    /// `FfiFileError` if the `.pagedata` could not be fetched, and `NotHeld` also when the
    /// document no longer lists the page.
    pub async fn page_template(
        &self,
        id: ItemId,
        page: FfiPageAt,
    ) -> Result<Option<FfiPageTemplate>, FfiFileError> {
        let library = self.library::<FfiFileError>()?;
        let reading = Self::page(&library, id, page)
            .await
            .map_err(|_| FfiFileError::from(NotHeld(id)))?;
        Ok(reading
            .template()
            .await?
            .and_then(crate::template::page_template_of))
    }

    /// open page `page` of document `id` for writing, an undrawn page as `model` writes it
    ///
    /// # Errors
    /// `FfiLibraryOpenPageError`.
    pub async fn open_page(
        &self,
        id: ItemId,
        page: FfiPageAt,
        model: FfiDeviceModel,
    ) -> Result<Arc<FfiPage>, FfiLibraryOpenPageError> {
        let library = self.library::<FfiLibraryOpenPageError>()?;
        let opening = Self::page(&library, id, page).await?;
        let open = opening.open(model.into()).await?;
        Ok(FfiPage::holding(PageHolder::Open(open)))
    }

    /// merge an open page into the library; a page that is not open is left as it is
    ///
    /// # Errors
    /// `FfiFetchError` if the account's copy could not be fetched.
    pub async fn close_page(&self, page: Arc<FfiPage>) -> Result<(), FfiFetchError> {
        match page.take() {
            PageHolder::Open(open) => Ok(open.close().await?),
            other => {
                *page.lock() = other;
                Ok(())
            }
        }
    }

    /// the document files whose local edits were not sent
    ///
    /// # Errors
    /// `SignedOut`.
    pub fn conflicts(&self) -> Result<Vec<FfiFileConflict>, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        Ok(library
            .conflicts()
            .map(|conflict| conflict.file().into())
            .collect())
    }

    /// the bytes of the file a conflict's local edits make
    ///
    /// # Errors
    /// `FfiConflictError`, with `Copy` once the conflict is discarded.
    pub async fn conflict_bytes(
        &self,
        id: ItemId,
        file: FfiEditableFile,
        hash: rmapi::FileHash,
    ) -> Result<Bytes, FfiConflictError> {
        let library = self.library::<FfiConflictError>()?;
        let found = library.conflicts().find(|conflict| {
            let kept = conflict.file();
            kept.id() == id && FfiEditableFile::from(kept.file()) == file && kept.hash() == hash
        });
        match found {
            Some(conflict) => Ok(Bytes(conflict.bytes().await?)),
            None => Err(rmapi::library::ConflictError::<TransportError>::Copy(
                rmapi::library::CopyError::Unavailable(hash),
            )
            .into()),
        }
    }

    /// discard a conflict's local copy and return whether it was still kept
    ///
    /// # Errors
    /// `SignedOut`.
    pub fn discard_conflict(
        &self,
        id: ItemId,
        file: FfiEditableFile,
        hash: rmapi::FileHash,
    ) -> Result<bool, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        let found = library.conflicts().find(|conflict| {
            let kept = conflict.file();
            kept.id() == id && FfiEditableFile::from(kept.file()) == file && kept.hash() == hash
        });
        Ok(found.is_some_and(rmapi::library::Conflict::discard))
    }

    /// fetch the account, merge it with the library and send the queued edits
    ///
    /// # Errors
    /// `FfiSyncError`.
    pub async fn sync(
        &self,
        join_running: bool,
        listener: Option<Arc<dyn FfiSyncListener>>,
    ) -> Result<FfiSyncOutcome, FfiSyncError> {
        let library = self.library::<FfiSyncError>()?;
        let options = SyncOptions { join_running };
        Ok(library
            .sync_with_progress(&options, hearing(listener))
            .await?
            .into())
    }

    /// sync until every edit made before the call is in the account, or `timeout_millis` pass
    ///
    /// # Errors
    /// `FfiUntilSentError`.
    pub async fn sync_until_sent(
        &self,
        timeout_millis: u64,
        listener: Option<Arc<dyn FfiSyncListener>>,
    ) -> Result<FfiSyncOutcome, FfiUntilSentError> {
        let library = self.library::<FfiUntilSentError>()?;
        Ok(library
            .sync_until_sent_with_progress(Duration::from_millis(timeout_millis), hearing(listener))
            .await?
            .into())
    }

    /// save the edits made since the last save
    ///
    /// # Errors
    /// `Platform` if the state store fails.
    pub async fn save(&self) -> Result<(), FfiPlatformError> {
        let library = self.library::<FfiPlatformError>()?;
        Ok(library.save().await?)
    }

    /// what the library's syncs are doing now
    ///
    /// # Errors
    /// `SignedOut`.
    pub fn status(&self) -> Result<FfiSyncStatus, FfiNotHeldError> {
        Ok(self.library::<FfiNotHeldError>()?.status().into())
    }

    /// the time a fetch last finished, in epoch milliseconds
    ///
    /// # Errors
    /// `SignedOut`.
    pub fn last_synced_at(&self) -> Result<Option<u64>, FfiNotHeldError> {
        Ok(self.library::<FfiNotHeldError>()?.last_synced_at())
    }

    /// the number of local edits waiting to be sent
    ///
    /// # Errors
    /// `SignedOut`.
    pub fn unsent(&self) -> Result<u64, FfiNotHeldError> {
        Ok(self.library::<FfiNotHeldError>()?.unsent() as u64)
    }

    /// the last roots replaced by writes that purged something, oldest first
    ///
    /// # Errors
    /// `SignedOut`.
    pub fn root_history(&self) -> Result<Vec<FfiRootBackup>, FfiNotHeldError> {
        let library = self.library::<FfiNotHeldError>()?;
        Ok(library.root_history().map(Into::into).collect())
    }

    /// the tag names the library uses, sorted
    ///
    /// # Errors
    /// `Platform` if the store fails.
    pub async fn tags(&self) -> Result<Vec<String>, FfiPlatformError> {
        let library = self.library::<FfiPlatformError>()?;
        let names = library.tags().await?;
        Ok(names.iter().map(ToOwned::to_owned).collect())
    }

    /// delete blobs in the store that no listed item, queued edit or open page refers to
    ///
    /// # Errors
    /// `FfiFetchError`.
    pub async fn prune_store(&self) -> Result<(), FfiFetchError> {
        let library = self.library::<FfiFetchError>()?;
        Ok(library.prune_store().await?)
    }

    /// empty the store, the blob cache and the saved state, and drop the library and its
    /// client
    ///
    /// # Errors
    /// `InUse` while an open page, a stream or a call holds the library, which then stays.
    pub async fn sign_out(&self) -> Result<(), FfiSignOutError> {
        if self.client.library().is_none() {
            return Err(FfiSignOutError::signed_out());
        }
        let library = self
            .client
            .take_library()
            .ok_or_else(FfiSignOutError::in_use)?;
        Ok(library.sign_out().await?)
    }
}

/// the library `loaded` gave, held by `client`, or its failure, kept for
/// [`take_failed_load`] with `core` back on its own
fn held_library(
    client: Arc<FfiClient>,
    core: Arc<CoreClient>,
    loaded: Result<CoreLibrary, CoreLoadFailed>,
) -> Result<Arc<FfiLibrary>, FfiLoadError> {
    match loaded {
        Ok(library) => {
            client.loaded(Arc::new(library));
            Ok(Arc::new(FfiLibrary { client }))
        }
        Err(failed) => {
            let error = FfiLoadError::from(failed.error());
            client.put_back(core);
            client.failed(failed);
            Err(error)
        }
    }
}

/// the load of `client` that failed last, to start fresh from, once
#[uniffi::export]
pub fn take_failed_load(client: Arc<FfiClient>) -> Option<Arc<FfiLoadFailed>> {
    client.take_failed_load().map(|failed| {
        Arc::new(FfiLoadFailed {
            client,
            failed: Mutex::new(Some(failed)),
        })
    })
}

/// a document's archive, zipped a file at a time as it is read
#[derive(uniffi::Object)]
pub struct FfiArchiveChunks(async_lock::Mutex<rmapi::library::ArchiveChunks<Shared>>);

impl std::fmt::Debug for FfiArchiveChunks {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("FfiArchiveChunks")
    }
}

#[uniffi::export]
impl FfiArchiveChunks {
    /// the next bytes of the zip, or `None` once it is all handed out; a call waits for one
    /// running
    ///
    /// # Errors
    /// `FfiLibraryExportError`, as `archive` fails.
    pub async fn next_chunk(&self) -> Result<Option<Bytes>, FfiLibraryExportError> {
        let chunk = self.0.lock().await.next_chunk().await?;
        Ok(chunk.map(Bytes))
    }
}

/// a failed load of a library, which starts an empty library of its client once
#[derive(uniffi::Object)]
pub struct FfiLoadFailed {
    client: Arc<FfiClient>,
    failed: Mutex<Option<CoreLoadFailed>>,
}

impl std::fmt::Debug for FfiLoadFailed {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("FfiLoadFailed")
    }
}

#[uniffi::export]
impl FfiLoadFailed {
    /// clear the platform's state store and start an empty library of the client, which drops
    /// the edits the state held; the blobs in the store stay
    ///
    /// # Errors
    /// `FfiLoadError::State` if the state store could not be cleared, whose failure
    /// [`take_failed_load`] then gives; `InUse` if it started fresh already, or the client is
    /// loading or loaded; `SignedOut`.
    pub async fn start_fresh(
        &self,
        options: FfiLibraryOptions,
    ) -> Result<Arc<FfiLibrary>, FfiLoadError> {
        if self.client.is_signed_out() {
            return Err(FfiLoadError::signed_out());
        }
        let core = self.client.take_client().ok_or_else(FfiLoadError::in_use)?;
        let Some(failed) = self
            .failed
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .take()
        else {
            self.client.put_back(core);
            return Err(FfiLoadError::in_use());
        };
        let chosen = LibraryOptions {
            fetch_pages: options.fetch_pages,
        };
        let started = failed.start_fresh(&chosen).await;
        held_library(Arc::clone(&self.client), core, started)
    }
}

/// empty `platform`'s store and saved state, as a sign-out does, with no library loaded
///
/// # Errors
/// `FfiPlatformError::Platform` if the store or the state store could not be emptied.
#[uniffi::export]
pub async fn erase_library(platform: Arc<dyn FfiPlatform>) -> Result<(), FfiPlatformError> {
    Ok(Library::erase(&ForeignPlatform::new(platform)).await?)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// what fails to compile unless `future` can move between threads
    fn assert_send<T: Send>(_future: &T) {}

    #[test]
    fn every_async_export_is_send() {
        // built from a library that cannot exist here, so only the types are checked
        let check = |library: &FfiLibrary,
                     client: Arc<FfiClient>,
                     page: Arc<FfiPage>,
                     id: ItemId,
                     page_id: PageId,
                     body: FfiDocumentBody,
                     field: FfiContentField| {
            assert_send(&FfiLibrary::load(
                Arc::clone(&client),
                default_library_options(),
            ));
            if let Some(failed) = take_failed_load(Arc::clone(&client)) {
                assert_send(&failed.start_fresh(default_library_options()));
            }
            assert_send(&library.archive(id));
            assert_send(&library.archive_chunks(id));
            assert_send(&library.store_files(id));
            assert_send(&library.store_file(id, String::new(), None));
            assert_send(&library.is_stored(id, String::new()));
            assert_send(&library.page_highlights(id, FfiPageAt::Index { index: 0 }));
            assert_send(&library.page_template(id, FfiPageAt::Index { index: 0 }));
            assert_send(&library.give_page_ids(id, 1));
            assert_send(&library.sync(true, None));
            assert_send(&library.sync_until_sent(1, None));
            assert_send(&library.save());
            assert_send(&library.close_page(page));
            assert_send(&library.open_page(
                id,
                FfiPageAt::Id { id: page_id },
                FfiDeviceModel::Rm110,
            ));
            assert_send(&library.sign_out());
            assert_send(&library.tag(id, String::new(), true));
            assert_send(&library.store_body(id, None, None));
            assert_send(&library.create_document(
                FfiPlace::Root,
                String::new(),
                body,
                crate::default_document_options(),
            ));
            assert_send(&library.set_field(id, field));
            assert_send(&library.wait_for_change(FfiLibraryVersion {
                stamp: 0,
                number: 0,
            }));
        };
        let _ = check;
    }
}
