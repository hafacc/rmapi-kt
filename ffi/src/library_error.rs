//! the library's error families as the host reads them
//!
//! Each family of `rmapi::library` is an error enum here with the same variants, each with the
//! core's description, and two more that only the binding has: `SignedOut` after the library
//! signed out, and, for the calls that need the library to themselves, `InUse`.

use crate::error::{FfiAccountError, family};
use crate::ids::FfiItemKind;
use crate::platform::TransportError;
use rmapi::library::{
    BodyError, ConflictError, ContentError, CopyError, CreateError, DefinitionError, DrawingError,
    ExportError, FetchError, FileError, LoadError, MoveError, NotHeld, OpenPageError, PageError,
    PurgeError, RestoreError, StoreBodyError, SyncError, UntilSentError,
};
use rmapi::{FileHash, ItemId, PageId};

/// the description of a call made after the library signed out
const SIGNED_OUT: &str = "the library signed out";

/// a family with a `SignedOut` variant, for a call after the library signed out
pub(crate) trait SignedOutError {
    /// the failure of a call after the library signed out
    fn signed_out() -> Self;
}

/// implement [`SignedOutError`] for families with a `SignedOut` variant
macro_rules! signed_out {
    ($($name:ident),* $(,)?) => {
        $(
            impl SignedOutError for $name {
                fn signed_out() -> Self {
                    Self::SignedOut {
                        description: SIGNED_OUT.to_owned(),
                    }
                }
            }
        )*
    };
}

/// why a page's local copy could not be read
#[derive(Debug, Clone, uniffi::Enum)]
pub enum FfiCopyError {
    /// the page's file is not a version 6 page, the one kind that is edited
    NotEditable {
        /// the core's message
        description: String,
    },
    /// the store no longer holds the copy
    Unavailable {
        /// the copy's hash
        hash: FileHash,
        /// the core's message
        description: String,
    },
    /// the copy, or an edit saved against it, could not be read
    Damaged {
        /// the copy's hash
        hash: FileHash,
        /// the core's message
        description: String,
    },
    /// a failure a newer core added
    Other {
        /// the core's message
        description: String,
    },
}

impl From<CopyError> for FfiCopyError {
    fn from(error: CopyError) -> Self {
        let description = crate::error::report(&error);
        match error {
            CopyError::Unavailable(hash) => Self::Unavailable { hash, description },
            CopyError::Damaged(hash) => Self::Damaged { hash, description },
            CopyError::NotEditable(_) => Self::NotEditable { description },
            _ => Self::Other { description },
        }
    }
}

/// a sync's failure, inside another family's
#[derive(Debug, Clone, uniffi::Enum)]
pub enum FfiSyncFailed {
    /// a call of the library's client failed
    Account {
        /// the account error
        error: FfiAccountError,
        /// the core's message
        description: String,
    },
    /// the platform's store could not be read or written
    Store {
        /// the platform's reason
        reason: String,
        /// the number the host keeps what its store threw under, or 0 for none
        failure: u64,
        /// the core's message
        description: String,
    },
    /// the library could not be saved through the platform's state store
    Save {
        /// the platform's reason
        reason: String,
        /// the number the host keeps what its store threw under, or 0 for none
        failure: u64,
        /// the core's message
        description: String,
    },
}

impl From<SyncError<TransportError>> for FfiSyncFailed {
    fn from(error: SyncError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            SyncError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            SyncError::Save(reason) => Self::Save {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            SyncError::Store(reason) => Self::Store {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            // a variant a newer core added, which reads as a store failure
            _ => Self::Store {
                reason: description.clone(),
                failure: 0,
                description,
            },
        }
    }
}

family! {
    /// a call that fails only if the library does not hold the item
    FfiNotHeldError {
        /// the library does not hold the item
        NotHeld { id: ItemId },
        /// the library signed out
        SignedOut {},
    }
}

impl From<NotHeld> for FfiNotHeldError {
    fn from(NotHeld(id): NotHeld) -> Self {
        Self::NotHeld {
            description: NotHeld(id).to_string(),
            id,
        }
    }
}

family! {
    /// why purging items of the trash failed
    FfiPurgeError {
        /// the library does not hold the item
        NotHeld { id: ItemId },
        /// neither the item nor a folder it is in is in the trash
        NotInTrash { id: ItemId },
        /// the library signed out
        SignedOut {},
    }
}

impl From<PurgeError> for FfiPurgeError {
    fn from(error: PurgeError) -> Self {
        let description = crate::error::report(&error);
        match error {
            PurgeError::NotInTrash(id) => Self::NotInTrash { id, description },
            PurgeError::NotHeld(id) => Self::NotHeld { id, description },
            _ => Self::signed_out(),
        }
    }
}

family! {
    /// why a library move failed
    FfiLibraryMoveError {
        /// the library does not hold the item
        NotHeld { id: ItemId },
        /// the parent is the item or is inside it
        ParentInsideItem { id: ItemId, parent: ItemId },
        /// the parent is a folder of another library
        ParentInOtherLibrary { id: ItemId, parent: ItemId },
        /// the library signed out
        SignedOut {},
    }
}

impl From<MoveError> for FfiLibraryMoveError {
    fn from(error: MoveError) -> Self {
        let description = crate::error::report(&error);
        match error {
            MoveError::ParentInsideItem { id, parent } => Self::ParentInsideItem {
                id,
                parent,
                description,
            },
            MoveError::ParentInOtherLibrary { id, parent } => Self::ParentInOtherLibrary {
                id,
                parent,
                description,
            },
            MoveError::NotHeld(id) => Self::NotHeld { id, description },
            _ => Self::signed_out(),
        }
    }
}

impl From<NotHeld> for FfiLibraryMoveError {
    fn from(error: NotHeld) -> Self {
        MoveError::from(error).into()
    }
}

family! {
    /// why a library restore failed
    FfiLibraryRestoreError {
        /// the library does not hold the item
        NotHeld { id: ItemId },
        /// neither the item nor a folder it is in is in the trash
        NotInTrash { id: ItemId },
        /// the parent is the item or is inside it
        ParentInsideItem { id: ItemId, parent: ItemId },
        /// the parent is in the trash
        ParentInTrash { id: ItemId, parent: ItemId },
        /// the parent is a folder of another library
        ParentInOtherLibrary { id: ItemId, parent: ItemId },
        /// the library signed out
        SignedOut {},
    }
}

impl From<RestoreError> for FfiLibraryRestoreError {
    fn from(error: RestoreError) -> Self {
        let description = crate::error::report(&error);
        match error {
            RestoreError::NotInTrash(id) => Self::NotInTrash { id, description },
            RestoreError::ParentInsideItem { id, parent } => Self::ParentInsideItem {
                id,
                parent,
                description,
            },
            RestoreError::ParentInTrash { id, parent } => Self::ParentInTrash {
                id,
                parent,
                description,
            },
            RestoreError::ParentInOtherLibrary { id, parent } => Self::ParentInOtherLibrary {
                id,
                parent,
                description,
            },
            RestoreError::NotHeld(id) => Self::NotHeld { id, description },
            _ => Self::signed_out(),
        }
    }
}

impl From<NotHeld> for FfiLibraryRestoreError {
    fn from(error: NotHeld) -> Self {
        RestoreError::from(error).into()
    }
}

family! {
    /// why creating a document in the library failed
    FfiLibraryCreateError {
        /// the platform could not read the body
        Body { reason: String, failure: u64 },
        /// the platform's store could not be read or written
        Store { reason: String, failure: u64 },
        /// the store does not hold the body named
        Unavailable { hash: FileHash },
        /// the library no longer holds the folder to create in
        NotHeld { id: ItemId },
        /// the library signed out
        SignedOut {},
    }
}

impl From<NotHeld> for FfiLibraryCreateError {
    fn from(error: NotHeld) -> Self {
        Self::NotHeld {
            description: crate::error::report(&error),
            id: error.0,
        }
    }
}

impl From<CreateError<TransportError>> for FfiLibraryCreateError {
    fn from(error: CreateError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            CreateError::Body(reason) => Self::Body {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            CreateError::Unavailable(hash) => Self::Unavailable { hash, description },
            CreateError::Store(reason) => Self::Store {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            _ => Self::Store {
                reason: description.clone(),
                failure: 0,
                description,
            },
        }
    }
}

family! {
    /// why reading a document's body failed
    FfiLibraryBodyError {
        /// a call of the library's client failed
        Account { error: FfiAccountError },
        /// the platform's store could not be read or written
        Store { reason: String, failure: u64 },
        /// the library does not hold the document
        NotHeld { id: ItemId },
        /// the document has no body of the kind asked for
        NoBody { id: ItemId, kind: Option<crate::files::FfiBodyKind> },
        /// the store dropped the body before it was read
        Unavailable { hash: FileHash },
        /// the library signed out
        SignedOut {},
    }
}

impl From<BodyError<TransportError>> for FfiLibraryBodyError {
    fn from(error: BodyError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            BodyError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            BodyError::NotHeld(id) => Self::NotHeld { id, description },
            BodyError::NoBody { id, kind } => Self::NoBody {
                id,
                kind: kind.map(Into::into),
                description,
            },
            BodyError::Unavailable(hash) => Self::Unavailable { hash, description },
            BodyError::Store(reason) => Self::Store {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            _ => Self::Store {
                reason: description.clone(),
                failure: 0,
                description,
            },
        }
    }
}

family! {
    /// why storing a document's body failed
    FfiStoreBodyError {
        /// a call of the library's client failed
        Account { error: FfiAccountError },
        /// the platform's store could not be read or written
        Store { reason: String, failure: u64 },
        /// the library does not hold the document
        NotHeld { id: ItemId },
        /// the document has no body of the kind asked for
        NoBody { id: ItemId, kind: Option<crate::files::FfiBodyKind> },
        /// the library signed out
        SignedOut {},
    }
}

impl From<StoreBodyError<TransportError>> for FfiStoreBodyError {
    fn from(error: StoreBodyError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            StoreBodyError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            StoreBodyError::NotHeld(id) => Self::NotHeld { id, description },
            StoreBodyError::NoBody { id, kind } => Self::NoBody {
                id,
                kind: kind.map(Into::into),
                description,
            },
            StoreBodyError::Store(reason) => Self::Store {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            _ => Self::Store {
                reason: description.clone(),
                failure: 0,
                description,
            },
        }
    }
}

family! {
    /// why a library call on a document's or folder's `.content` failed
    FfiContentError {
        /// the platform's store could not be read or written
        Store { reason: String, failure: u64 },
        /// the library does not hold the item
        NotHeld { id: ItemId },
        /// the `.content` the account holds for the item is missing or not of its kind
        WrongContent { id: ItemId, kind: FfiItemKind },
        /// the document no longer lists the page
        PageNotFound { id: ItemId, page: PageId },
        /// the page is of another document
        OtherDocument { page: PageId },
        /// the local copy the edit builds on could not be read
        Copy { error: FfiCopyError },
        /// the page list could not be edited, as `error` says unless a newer core added the
        /// failure
        Edit { error: Option<crate::files::FfiContentEditError> },
        /// the library signed out
        SignedOut {},
    }
}

impl From<ContentError<TransportError>> for FfiContentError {
    fn from(error: ContentError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            ContentError::NotHeld(id) => Self::NotHeld { id, description },
            ContentError::WrongContent { id, kind } => Self::WrongContent {
                id,
                kind: kind.into(),
                description,
            },
            ContentError::PageNotFound { id, page } => Self::PageNotFound {
                id,
                page,
                description,
            },
            ContentError::OtherDocument(page) => Self::OtherDocument { page, description },
            ContentError::Copy(copy) => Self::Copy {
                error: copy.into(),
                description,
            },
            ContentError::Edit(error) => Self::Edit {
                error: Some(error.into()),
                description,
            },
            ContentError::Store(reason) => Self::Store {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            _ => Self::Edit {
                error: None,
                description,
            },
        }
    }
}

impl From<NotHeld> for FfiContentError {
    fn from(error: NotHeld) -> Self {
        ContentError::<TransportError>::from(error).into()
    }
}

family! {
    /// why reading a page of a document in the library, or its highlights, failed
    FfiLibraryPageError {
        /// a call of the library's client failed
        Account { error: FfiAccountError },
        /// the platform's store could not be read or written
        Store { reason: String, failure: u64 },
        /// the library does not hold the document
        NotHeld { id: ItemId },
        /// the `.content` the account holds for the document is missing or not a document's
        WrongContent { id: ItemId, kind: FfiItemKind },
        /// the document no longer lists the page
        PageNotFound { id: ItemId, page: PageId },
        /// the page, or the edits to it or to the `.content`, could not be read
        Copy { error: FfiCopyError },
        /// the library signed out
        SignedOut {},
    }
}

impl From<PageError<TransportError>> for FfiLibraryPageError {
    fn from(error: PageError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            PageError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            PageError::NotHeld(id) => Self::NotHeld { id, description },
            PageError::WrongContent { id, kind } => Self::WrongContent {
                id,
                kind: kind.into(),
                description,
            },
            PageError::PageNotFound { id, page } => Self::PageNotFound {
                id,
                page,
                description,
            },
            PageError::Copy(copy) => Self::Copy {
                error: copy.into(),
                description,
            },
            PageError::Store(reason) => Self::Store {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            _ => Self::Store {
                reason: description.clone(),
                failure: 0,
                description,
            },
        }
    }
}

impl From<FfiContentError> for FfiLibraryPageError {
    fn from(error: FfiContentError) -> Self {
        match error {
            FfiContentError::Store {
                reason,
                failure,
                description,
            } => Self::Store {
                reason,
                failure,
                description,
            },
            FfiContentError::NotHeld { id, description } => Self::NotHeld { id, description },
            FfiContentError::WrongContent {
                id,
                kind,
                description,
            } => Self::WrongContent {
                id,
                kind,
                description,
            },
            FfiContentError::PageNotFound {
                id,
                page,
                description,
            } => Self::PageNotFound {
                id,
                page,
                description,
            },
            FfiContentError::Copy { error, description } => Self::Copy { error, description },
            FfiContentError::SignedOut { description } => Self::SignedOut { description },
            // a page lookup edits nothing, so these do not come from one
            FfiContentError::OtherDocument { description, .. }
            | FfiContentError::Edit { description, .. } => Self::Store {
                reason: description.clone(),
                failure: 0,
                description,
            },
        }
    }
}

family! {
    /// why opening a page of a document in the library failed
    FfiLibraryOpenPageError {
        /// a call of the library's client failed
        Account { error: FfiAccountError },
        /// the platform's store could not be read or written
        Store { reason: String, failure: u64 },
        /// the library does not hold the document
        NotHeld { id: ItemId },
        /// the `.content` the account holds for the document is missing or not a document's
        WrongContent { id: ItemId, kind: FfiItemKind },
        /// the document no longer lists the page
        PageNotFound { id: ItemId, page: PageId },
        /// the document lists no page ids
        NoPageIds { id: ItemId },
        /// the page is not a version 6 page, or it or the edits to it could not be read
        Copy { error: FfiCopyError },
        /// the page is already open, here or through the library's client
        AlreadyOpen { id: ItemId, page: PageId },
        /// the library signed out
        SignedOut {},
    }
}

impl From<OpenPageError<TransportError>> for FfiLibraryOpenPageError {
    fn from(error: OpenPageError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            OpenPageError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            OpenPageError::NotHeld(id) => Self::NotHeld { id, description },
            OpenPageError::WrongContent { id, kind } => Self::WrongContent {
                id,
                kind: kind.into(),
                description,
            },
            OpenPageError::PageNotFound { id, page } => Self::PageNotFound {
                id,
                page,
                description,
            },
            OpenPageError::NoPageIds(id) => Self::NoPageIds { id, description },
            OpenPageError::Copy(copy) => Self::Copy {
                error: copy.into(),
                description,
            },
            OpenPageError::AlreadyOpen(open) => Self::AlreadyOpen {
                id: open.id,
                page: open.page,
                description,
            },
            OpenPageError::Store(reason) => Self::Store {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            _ => Self::Store {
                reason: description.clone(),
                failure: 0,
                description,
            },
        }
    }
}

impl From<FfiLibraryPageError> for FfiLibraryOpenPageError {
    fn from(error: FfiLibraryPageError) -> Self {
        match error {
            FfiLibraryPageError::Account { error, description } => {
                Self::Account { error, description }
            }
            FfiLibraryPageError::Store {
                reason,
                failure,
                description,
            } => Self::Store {
                reason,
                failure,
                description,
            },
            FfiLibraryPageError::NotHeld { id, description } => Self::NotHeld { id, description },
            FfiLibraryPageError::WrongContent {
                id,
                kind,
                description,
            } => Self::WrongContent {
                id,
                kind,
                description,
            },
            FfiLibraryPageError::PageNotFound {
                id,
                page,
                description,
            } => Self::PageNotFound {
                id,
                page,
                description,
            },
            FfiLibraryPageError::Copy { error, description } => Self::Copy { error, description },
            FfiLibraryPageError::SignedOut { description } => Self::SignedOut { description },
        }
    }
}

impl From<FfiContentError> for FfiLibraryOpenPageError {
    fn from(error: FfiContentError) -> Self {
        FfiLibraryPageError::from(error).into()
    }
}

family! {
    /// why reading a template's definition, or queuing edits to it, failed
    FfiDefinitionError {
        /// a call of the library's client failed
        Account { error: FfiAccountError },
        /// the platform's store could not be read or written
        Store { reason: String, failure: u64 },
        /// the library does not hold the template
        NotHeld { id: ItemId },
        /// the account lists no `.template`, the definition, for the template
        NoDefinition { id: ItemId },
        /// the definition, or the edits to it, could not be read
        Copy { error: FfiCopyError },
        /// the library signed out
        SignedOut {},
    }
}

impl From<DefinitionError<TransportError>> for FfiDefinitionError {
    fn from(error: DefinitionError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            DefinitionError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            DefinitionError::NotHeld(id) => Self::NotHeld { id, description },
            DefinitionError::NoDefinition(id) => Self::NoDefinition { id, description },
            DefinitionError::Copy(copy) => Self::Copy {
                error: copy.into(),
                description,
            },
            DefinitionError::Store(reason) => Self::Store {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            _ => Self::Store {
                reason: description.clone(),
                failure: 0,
                description,
            },
        }
    }
}

impl From<NotHeld> for FfiDefinitionError {
    fn from(error: NotHeld) -> Self {
        DefinitionError::<TransportError>::from(error).into()
    }
}

family! {
    /// why drawing a template for a page size failed
    FfiDrawingError {
        /// a call of the library's client failed
        Account { error: FfiAccountError },
        /// the platform's store could not be read or written
        Store { reason: String, failure: u64 },
        /// the library holds no template item `id`
        NotHeld { id: ItemId },
        /// the account lists no `.template`, the definition, for the template
        NoDefinition { id: ItemId },
        /// the template is one the tablet holds that rmapi has no version of
        OnTablet {},
        /// the definition, or the edits to it, could not be read
        Copy { error: FfiCopyError },
        /// the definition could not be laid out
        Layout { error: crate::template::FfiLayoutError },
        /// the library signed out
        SignedOut {},
    }
}

impl From<DrawingError<TransportError>> for FfiDrawingError {
    fn from(error: DrawingError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            DrawingError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            DrawingError::NotHeld(id) => Self::NotHeld { id, description },
            DrawingError::NoDefinition(id) => Self::NoDefinition { id, description },
            DrawingError::OnTablet => Self::OnTablet { description },
            DrawingError::Copy(copy) => Self::Copy {
                error: copy.into(),
                description,
            },
            DrawingError::Layout(error) => Self::Layout {
                error: error.into(),
                description,
            },
            DrawingError::Store(reason) => Self::Store {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            _ => Self::Store {
                reason: description.clone(),
                failure: 0,
                description,
            },
        }
    }
}

family! {
    /// why writing a document of the library as an archive failed
    FfiLibraryExportError {
        /// a call of the library's client failed
        Account { error: FfiAccountError },
        /// the platform's store could not be read or written
        Store { reason: String, failure: u64 },
        /// the library does not hold the document
        NotHeld { id: ItemId },
        /// a page, or the edits to it or to the `.content`, could not be read
        Copy { error: FfiCopyError },
        /// the archive could not be written
        Unwritable {},
        /// the library signed out
        SignedOut {},
    }
}

impl From<ExportError<TransportError>> for FfiLibraryExportError {
    fn from(error: ExportError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            ExportError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            ExportError::NotHeld(id) => Self::NotHeld { id, description },
            ExportError::Copy(copy) => Self::Copy {
                error: copy.into(),
                description,
            },
            ExportError::Unwritable(_) => Self::Unwritable { description },
            ExportError::Store(reason) => Self::Store {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            _ => Self::Store {
                reason: description.clone(),
                failure: 0,
                description,
            },
        }
    }
}

impl From<NotHeld> for FfiLibraryExportError {
    fn from(NotHeld(id): NotHeld) -> Self {
        Self::NotHeld {
            description: NotHeld(id).to_string(),
            id,
        }
    }
}

family! {
    /// why reading a conflict's local copy failed
    FfiConflictError {
        /// the platform's store could not be read or written
        Store { reason: String, failure: u64 },
        /// the local copy was discarded or could not be read
        Copy { error: FfiCopyError },
        /// the library signed out
        SignedOut {},
    }
}

impl From<ConflictError<TransportError>> for FfiConflictError {
    fn from(error: ConflictError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            ConflictError::Copy(copy) => Self::Copy {
                error: copy.into(),
                description,
            },
            ConflictError::Store(reason) => Self::Store {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            _ => Self::Store {
                reason: description.clone(),
                failure: 0,
                description,
            },
        }
    }
}

family! {
    /// why a sync failed
    FfiSyncError {
        /// a call of the library's client failed
        Account { error: FfiAccountError },
        /// the platform's store could not be read or written
        Store { reason: String, failure: u64 },
        /// the library could not be saved through the platform's state store
        Save { reason: String, failure: u64 },
        /// the library signed out
        SignedOut {},
    }
}

impl From<SyncError<TransportError>> for FfiSyncError {
    fn from(error: SyncError<TransportError>) -> Self {
        match FfiSyncFailed::from(error) {
            FfiSyncFailed::Account { error, description } => Self::Account { error, description },
            FfiSyncFailed::Store {
                reason,
                failure,
                description,
            } => Self::Store {
                reason,
                failure,
                description,
            },
            FfiSyncFailed::Save {
                reason,
                failure,
                description,
            } => Self::Save {
                reason,
                failure,
                description,
            },
        }
    }
}

family! {
    /// why fetching for the library failed
    FfiFetchError {
        /// a call of the library's client failed
        Account { error: FfiAccountError },
        /// the platform's store could not be read or written
        Store { reason: String, failure: u64 },
        /// the library signed out
        SignedOut {},
    }
}

impl From<FetchError<TransportError>> for FfiFetchError {
    fn from(error: FetchError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            FetchError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            FetchError::Store(reason) => Self::Store {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            _ => Self::Store {
                reason: description.clone(),
                failure: 0,
                description,
            },
        }
    }
}

family! {
    /// why reading an item's file failed
    FfiFileError {
        /// a call of the library's client failed
        Account { error: FfiAccountError },
        /// the platform's store could not be read or written
        Store { reason: String, failure: u64 },
        /// the library does not hold the item
        NotHeld { id: ItemId },
        /// the library signed out
        SignedOut {},
    }
}

impl From<FileError<TransportError>> for FfiFileError {
    fn from(error: FileError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            FileError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            FileError::NotHeld(id) => Self::NotHeld { id, description },
            FileError::Store(reason) => Self::Store {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            _ => Self::Store {
                reason: description.clone(),
                failure: 0,
                description,
            },
        }
    }
}

impl From<NotHeld> for FfiFileError {
    fn from(NotHeld(id): NotHeld) -> Self {
        Self::NotHeld {
            description: NotHeld(id).to_string(),
            id,
        }
    }
}

family! {
    /// why syncing until the edits are sent failed
    FfiUntilSentError {
        /// a sync failed in a way an immediate retry would not get past
        Sync { error: FfiSyncFailed },
        /// the retries ran past the timeout, with the last failure if there was one
        TimedOut { last: Option<FfiAccountError> },
        /// edits made before the call are of items the account holds in a form the library
        /// cannot read
        Withheld { ids: Vec<ItemId> },
        /// the library signed out
        SignedOut {},
    }
}

impl From<UntilSentError<TransportError>> for FfiUntilSentError {
    fn from(error: UntilSentError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            UntilSentError::Sync(error) => Self::Sync {
                error: error.into(),
                description,
            },
            UntilSentError::TimedOut(last) => Self::TimedOut {
                last: last.map(Into::into),
                description,
            },
            UntilSentError::Withheld(ids) => Self::Withheld {
                ids: ids.into_vec(),
                description,
            },
            _ => Self::TimedOut {
                last: None,
                description,
            },
        }
    }
}

family! {
    /// why a library could not be loaded
    FfiLoadError {
        /// the platform's state store could not be read
        State { reason: String, failure: u64 },
        /// the bytes were written in a version this build cannot read
        Version { found: u32, expected: u32 },
        /// the bytes are not a snapshot or a log entry
        Malformed {},
        /// the log is missing entries
        Gap { expected: u64, found: u64 },
        /// a call or a stream still holds the client
        InUse {},
        /// the library the client was loaded into signed out
        SignedOut {},
    }
}

impl From<&LoadError<TransportError>> for FfiLoadError {
    fn from(error: &LoadError<TransportError>) -> Self {
        let description = crate::error::report(&error);
        match error {
            LoadError::State(reason) => Self::State {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            LoadError::Version { found, expected } => Self::Version {
                found: *found,
                expected: *expected,
                description,
            },
            LoadError::Gap { expected, found } => Self::Gap {
                expected: *expected,
                found: *found,
                description,
            },
            _ => Self::Malformed { description },
        }
    }
}

family! {
    /// a call that fails only if the platform does
    FfiPlatformError {
        /// the platform's store or state store failed
        Platform { reason: String, failure: u64 },
        /// the library signed out
        SignedOut {},
    }
}

impl From<TransportError> for FfiPlatformError {
    fn from(error: TransportError) -> Self {
        Self::Platform {
            description: crate::error::report(&error),
            reason: error.reason(),
            failure: error.failure(),
        }
    }
}

family! {
    /// why signing out failed
    FfiSignOutError {
        /// the platform's store or state store could not be emptied
        Platform { reason: String, failure: u64 },
        /// an open page, a stream or a call still holds the library
        InUse {},
        /// the library signed out already
        SignedOut {},
    }
}

impl From<TransportError> for FfiSignOutError {
    fn from(error: TransportError) -> Self {
        Self::Platform {
            description: crate::error::report(&error),
            reason: error.reason(),
            failure: error.failure(),
        }
    }
}

impl FfiSignOutError {
    /// the failure of a sign-out while something holds the library
    pub(crate) fn in_use() -> Self {
        Self::InUse {
            description: "an open page, a stream or a call still holds the library".to_owned(),
        }
    }
}

impl FfiLoadError {
    /// the failure of a load while something holds the client
    pub(crate) fn in_use() -> Self {
        Self::InUse {
            description: "a call or a stream still holds the client".to_owned(),
        }
    }
}

signed_out!(
    FfiNotHeldError,
    FfiPurgeError,
    FfiLibraryMoveError,
    FfiLibraryRestoreError,
    FfiLibraryCreateError,
    FfiLibraryBodyError,
    FfiStoreBodyError,
    FfiContentError,
    FfiLibraryPageError,
    FfiLibraryOpenPageError,
    FfiDefinitionError,
    FfiDrawingError,
    FfiLibraryExportError,
    FfiConflictError,
    FfiSyncError,
    FfiFetchError,
    FfiFileError,
    FfiUntilSentError,
    FfiLoadError,
    FfiPlatformError,
    FfiSignOutError,
);
