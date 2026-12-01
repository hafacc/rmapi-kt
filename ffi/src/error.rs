//! the core's error families as the host reads them
//!
//! Each family of the core is an error enum here with the same variants, each carrying the
//! core's description. A family's `Account` variant holds the account error the core's does.
//! The Kotlin module turns each into its exception of the same name.

use crate::bytes::Bytes;
use crate::ids::{FfiItemKind, FfiRef, WrongKind};
use crate::platform::TransportError;
use rmapi::raw::Generation;
use rmapi::{
    AlreadyOpen, DocumentRef, FileHash, FolderRef, ItemId, ItemRef, PageId, TemplateRef, TypedRef,
    ValidationError,
};
use std::fmt::{Debug, Display};

/// the core's error type for this crate's platform
pub(crate) type Account = rmapi::Error<TransportError>;

/// the name of an enum value's variant, as its `Debug` spells it
pub(crate) fn variant_name(value: &impl Debug) -> String {
    let spelled = format!("{value:?}");
    spelled
        .split(|character: char| !character.is_alphanumeric() && character != '_')
        .next()
        .unwrap_or_default()
        .to_owned()
}

/// declare an error family, each variant with the core's message
macro_rules! family {
    (@arm $name:ident $variant:ident $binding:ident) => {
        $name::$variant { description: $binding }
    };
    (@arm $name:ident $variant:ident $binding:ident $($field:ident)+) => {
        $name::$variant { description: $binding, .. }
    };
    (
        $(#[$doc:meta])*
        $name:ident {
            $(
                $(#[$variant_doc:meta])*
                $variant:ident { $($(#[$field_doc:meta])* $field:ident : $type:ty),* $(,)? }
            ),* $(,)?
        }
    ) => {
        $(#[$doc])*
        #[derive(Debug, Clone, uniffi::Error)]
        pub enum $name {
            $(
                $(#[$variant_doc])*
                $variant {
                    $($(#[$field_doc])* #[doc = "what the failure names"] $field: $type,)*
                    /// the core's message
                    description: String,
                },
            )*
        }

        impl std::fmt::Display for $name {
            fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
                let description = match self {
                    $(family!(@arm $name $variant description $($field)*) => description,)*
                };
                formatter.write_str(description)
            }
        }

        impl std::error::Error for $name {}
    };
}
pub(crate) use family;

/// `error`'s message followed by the message of each of its sources
pub(crate) fn report(error: &impl std::error::Error) -> String {
    let mut report = error.to_string();
    let mut source = error.source();
    while let Some(cause) = source {
        report.push_str(": ");
        report.push_str(&cause.to_string());
        source = cause.source();
    }
    report
}

/// an account error: a request that failed, as the core's `Error` says
#[derive(Debug, Clone, uniffi::Enum)]
pub enum FfiAccountError {
    /// the request got no answer
    Transport {
        /// the platform's reason
        reason: String,
        /// the core's message
        description: String,
    },
    /// the platform's blob store or state store failed
    Store {
        /// the platform's reason
        reason: String,
        /// the number the host keeps what its store threw under, or 0 for none
        failure: u64,
        /// the core's message
        description: String,
    },
    /// another client wrote the root first
    GenerationConflict {
        /// the stale generation this client sent
        sent: Generation,
        /// the core's message
        description: String,
    },
    /// the server answered outside 2xx
    Status {
        /// the http status
        status: u16,
        /// the body
        body: Bytes,
        /// the core's message
        description: String,
    },
    /// something the account sent did not match what the core expects
    Validation {
        /// the error
        error: FfiValidation,
    },
    /// the platform gave a different number of answers than it was asked for
    Unanswered {
        /// the number asked
        asked: u64,
        /// the number answered
        answered: u64,
        /// the core's message
        description: String,
    },
}

/// something the account sent that the core cannot read
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiValidation {
    /// the core's name for why, such as `NotAUuid`
    pub kind: String,
    /// the text that failed, if it came from the server
    pub text: Option<String>,
    /// the core's message
    pub description: String,
}

impl From<&ValidationError> for FfiValidation {
    fn from(error: &ValidationError) -> Self {
        Self {
            kind: variant_name(error.kind()),
            text: error.text().map(ToOwned::to_owned),
            description: report(&error),
        }
    }
}

impl From<Account> for FfiAccountError {
    fn from(error: Account) -> Self {
        let description = report(&error);
        match error {
            rmapi::Error::Transport(TransportError::Store { reason, failure }) => Self::Store {
                reason,
                failure,
                description,
            },
            rmapi::Error::Transport(reason) => Self::Transport {
                reason: reason.reason(),
                description,
            },
            rmapi::Error::GenerationConflict { sent } => {
                Self::GenerationConflict { sent, description }
            }
            rmapi::Error::Status { status, body } => Self::Status {
                status,
                body: Bytes(body),
                description,
            },
            rmapi::Error::Validation(invalid) => Self::Validation {
                error: (&invalid).into(),
            },
            rmapi::Error::Unanswered { asked, answered } => Self::Unanswered {
                asked: asked as u64,
                answered: answered as u64,
                description,
            },
            other => Self::Transport {
                reason: other.to_string(),
                description: other.to_string(),
            },
        }
    }
}

family! {
    /// a call that fails only as a request can
    FfiError {
        /// a request failed
        Account { error: FfiAccountError },
    }
}

impl From<Account> for FfiError {
    fn from(error: Account) -> Self {
        Self::Account {
            description: report(&error),
            error: error.into(),
        }
    }
}

family! {
    /// text that is not what it should be
    FfiParseError {
        /// the text is not of the form asked for
        Invalid {},
        /// `TokenError::NotAJwt`
        TokenNotAJwt {},
        /// `TokenError::NoDeviceId`
        TokenNoDeviceId {},
        /// `TokenError::NoAccount`
        TokenNoAccount {},
        /// `ConnectCodeError`: a connect code of `found` characters
        ConnectCode { found: u64 },
        /// `ParseIdError`
        Id {},
        /// `ParseHashError`
        Hash {},
    }
}

/// the parse error of a failure's description
pub(crate) fn parse_failure(error: &impl Display) -> FfiParseError {
    FfiParseError::Invalid {
        description: error.to_string(),
    }
}

impl From<rmapi::TokenError> for FfiParseError {
    fn from(error: rmapi::TokenError) -> Self {
        let description = report(&error);
        match error {
            rmapi::TokenError::NotAJwt => Self::TokenNotAJwt { description },
            rmapi::TokenError::NoDeviceId => Self::TokenNoDeviceId { description },
            rmapi::TokenError::NoAccount => Self::TokenNoAccount { description },
            _ => Self::Invalid { description },
        }
    }
}

impl From<rmapi::ConnectCodeError> for FfiParseError {
    fn from(error: rmapi::ConnectCodeError) -> Self {
        Self::ConnectCode {
            found: u64::try_from(error.found).unwrap_or(u64::MAX),
            description: report(&error),
        }
    }
}

impl From<rmapi::ParseIdError> for FfiParseError {
    fn from(error: rmapi::ParseIdError) -> Self {
        Self::Id {
            description: report(&error),
        }
    }
}

impl From<rmapi::ParseHashError> for FfiParseError {
    fn from(error: rmapi::ParseHashError) -> Self {
        Self::Hash {
            description: report(&error),
        }
    }
}

/// a reference that crosses to the host with the kind its type names
pub(crate) trait Crossing: Copy {
    /// the reference as the host holds it
    fn crossing(self) -> FfiRef;
}

impl Crossing for ItemRef {
    fn crossing(self) -> FfiRef {
        FfiRef::any(self)
    }
}

impl Crossing for DocumentRef {
    fn crossing(self) -> FfiRef {
        FfiRef::typed(TypedRef::Document(self))
    }
}

impl Crossing for FolderRef {
    fn crossing(self) -> FfiRef {
        FfiRef::typed(TypedRef::Folder(self))
    }
}

impl Crossing for TemplateRef {
    fn crossing(self) -> FfiRef {
        FfiRef::typed(TypedRef::Template(self))
    }
}

/// an error holding the item's newer reference, which takes the kind of the one given
pub(crate) trait Kinded {
    /// the error with its newer reference of `kind`
    #[must_use]
    fn kinded(self, kind: Option<FfiItemKind>) -> Self;
}

/// implement `Kinded` for families whose `HashChanged` holds the newer reference
macro_rules! kinded {
    ($($name:ident),* $(,)?) => {
        $(
            impl Kinded for $name {
                fn kinded(self, kind: Option<FfiItemKind>) -> Self {
                    match self {
                        Self::HashChanged { current, description } => Self::HashChanged {
                            current: FfiRef { kind, ..current },
                            description,
                        },
                        other => other,
                    }
                }
            }
        )*
    };
}

kinded!(
    FfiItemError,
    FfiMoveError,
    FfiRestoreError,
    FfiPutPageError,
    FfiPushError
);

family! {
    /// why an edit of one item failed
    FfiItemError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the item changed since the reference was read, and is now at `current`
        HashChanged { current: FfiRef },
        /// the account lists no such item
        NotFound { id: ItemId },
    }
}

impl<K: rmapi::kind::Kind> From<rmapi::ItemError<TransportError, K>> for FfiItemError
where
    ItemRef<K>: Crossing,
{
    fn from(error: rmapi::ItemError<TransportError, K>) -> Self {
        let description = report(&error);
        match error {
            rmapi::ItemError::HashChanged { current } => Self::HashChanged {
                current: current.crossing(),
                description,
            },
            rmapi::ItemError::NotFound(id) => Self::NotFound { id, description },
            rmapi::ItemError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            other => unknown_account(other),
        }
    }
}

/// a variant a newer core added, which reads as a transport failure with its description
fn unknown_account<E: From<Account>>(other: impl Display) -> E {
    E::from(rmapi::Error::Transport(TransportError::Failed {
        reason: other.to_string(),
    }))
}

impl From<Account> for FfiItemError {
    fn from(error: Account) -> Self {
        Self::Account {
            description: report(&error),
            error: error.into(),
        }
    }
}

impl From<WrongKind> for FfiItemError {
    fn from(_: WrongKind) -> Self {
        wrong_kind()
    }
}

/// the account error of a reference of the wrong kind, which the host's types rule out
pub(crate) fn wrong_kind<E: From<Account>>() -> E {
    E::from(rmapi::Error::Transport(TransportError::Failed {
        reason: "the reference is of another kind".to_owned(),
    }))
}

/// implement `From<Account>` and `From<WrongKind>` for a family with an `Account` variant
macro_rules! account_family {
    ($($name:ident),* $(,)?) => {
        $(
            impl From<$crate::error::Account> for $name {
                fn from(error: $crate::error::Account) -> Self {
                    Self::Account {
                        description: $crate::error::report(&error),
                        error: error.into(),
                    }
                }
            }

            impl From<$crate::ids::WrongKind> for $name {
                fn from(_: $crate::ids::WrongKind) -> Self {
                    $crate::error::wrong_kind()
                }
            }
        )*
    };
}

impl From<WrongKind> for FfiError {
    fn from(_: WrongKind) -> Self {
        wrong_kind()
    }
}

family! {
    /// why `check_kind` failed
    FfiKindError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the item is of another kind
        WrongKind { id: ItemId, expected: FfiItemKind, actual: FfiItemKind },
    }
}

account_family!(FfiKindError);

impl From<rmapi::KindError<TransportError>> for FfiKindError {
    fn from(error: rmapi::KindError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::KindError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::KindError::WrongKind {
                id,
                expected,
                actual,
            } => Self::WrongKind {
                id,
                expected: expected.into(),
                actual: actual.into(),
                description,
            },
            other => unknown_account(other),
        }
    }
}

family! {
    /// why a move failed
    FfiMoveError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the item changed since the reference was read
        HashChanged { current: FfiRef },
        /// the account lists no such item
        NotFound { id: ItemId },
        /// the destination folder is the item or inside it
        ParentInsideItem { id: ItemId, parent: ItemId },
        /// the destination folder does not exist
        ParentNotFound { id: ItemId, parent: ItemId },
    }
}

account_family!(FfiMoveError);

impl<K: rmapi::kind::Kind> From<rmapi::MoveError<TransportError, K>> for FfiMoveError
where
    ItemRef<K>: Crossing,
{
    fn from(error: rmapi::MoveError<TransportError, K>) -> Self {
        let description = report(&error);
        match error {
            rmapi::MoveError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::MoveError::HashChanged { current } => Self::HashChanged {
                current: current.crossing(),
                description,
            },
            rmapi::MoveError::NotFound(id) => Self::NotFound { id, description },
            rmapi::MoveError::ParentInsideItem { id, parent } => Self::ParentInsideItem {
                id,
                parent,
                description,
            },
            rmapi::MoveError::ParentNotFound { id, parent } => Self::ParentNotFound {
                id,
                parent,
                description,
            },
            other => unknown_account(other),
        }
    }
}

family! {
    /// why a move of many items failed
    FfiMoveManyError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the destination folder is one of the items or inside one
        ParentInsideItem { id: ItemId, parent: ItemId },
        /// the destination folder does not exist
        ParentNotFound { id: ItemId, parent: ItemId },
    }
}

account_family!(FfiMoveManyError);

impl From<rmapi::MoveManyError<TransportError>> for FfiMoveManyError {
    fn from(error: rmapi::MoveManyError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::MoveManyError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::MoveManyError::ParentInsideItem { id, parent } => Self::ParentInsideItem {
                id,
                parent,
                description,
            },
            rmapi::MoveManyError::ParentNotFound { id, parent } => Self::ParentNotFound {
                id,
                parent,
                description,
            },
            other => unknown_account(other),
        }
    }
}

family! {
    /// why a restore failed
    FfiRestoreError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the item changed since the reference was read
        HashChanged { current: FfiRef },
        /// the account lists no such item
        NotFound { id: ItemId },
        /// the item is not in the trash
        NotInTrash { id: ItemId },
        /// the folder to restore into is in the trash
        ParentInTrash { id: ItemId, parent: ItemId },
        /// the folder to restore into is the item or inside it
        ParentInsideItem { id: ItemId, parent: ItemId },
        /// the folder to restore into does not exist
        ParentNotFound { id: ItemId, parent: ItemId },
    }
}

account_family!(FfiRestoreError);

impl<K: rmapi::kind::Kind> From<rmapi::RestoreError<TransportError, K>> for FfiRestoreError
where
    ItemRef<K>: Crossing,
{
    fn from(error: rmapi::RestoreError<TransportError, K>) -> Self {
        let description = report(&error);
        match error {
            rmapi::RestoreError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::RestoreError::HashChanged { current } => Self::HashChanged {
                current: current.crossing(),
                description,
            },
            rmapi::RestoreError::NotFound(id) => Self::NotFound { id, description },
            rmapi::RestoreError::NotInTrash(id) => Self::NotInTrash { id, description },
            rmapi::RestoreError::ParentInTrash { id, parent } => Self::ParentInTrash {
                id,
                parent,
                description,
            },
            rmapi::RestoreError::ParentInsideItem { id, parent } => Self::ParentInsideItem {
                id,
                parent,
                description,
            },
            rmapi::RestoreError::ParentNotFound { id, parent } => Self::ParentNotFound {
                id,
                parent,
                description,
            },
            other => unknown_account(other),
        }
    }
}

family! {
    /// why purging items of the trash failed
    FfiPurgeItemsError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the account lists no such item
        NotFound { id: ItemId },
        /// neither the item nor a folder it is in is in the trash
        NotInTrash { id: ItemId },
    }
}

account_family!(FfiPurgeItemsError);

impl From<rmapi::PurgeItemsError<TransportError>> for FfiPurgeItemsError {
    fn from(error: rmapi::PurgeItemsError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::PurgeItemsError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::PurgeItemsError::NotFound(id) => Self::NotFound { id, description },
            rmapi::PurgeItemsError::NotInTrash(id) => Self::NotInTrash { id, description },
            other => unknown_account(other),
        }
    }
}

family! {
    /// why a folder's or template's create failed
    FfiCreateError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the folder to create in does not exist
        ParentNotFound { parent: ItemId },
    }
}

family! {
    /// why a document's create failed
    FfiCreateDocumentError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the body could not be read
        Body { reason: String, failure: u64 },
        /// the folder to create in does not exist
        ParentNotFound { parent: ItemId },
        /// the store does not hold the stored body named
        Unavailable { hash: FileHash },
    }
}

account_family!(FfiCreateError, FfiCreateDocumentError);

impl From<rmapi::CreateDocumentError<TransportError>> for FfiCreateDocumentError {
    fn from(error: rmapi::CreateDocumentError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::CreateDocumentError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::CreateDocumentError::Body(reason) => Self::Body {
                reason: reason.reason(),
                failure: reason.failure(),
                description,
            },
            rmapi::CreateDocumentError::ParentNotFound { parent } => Self::ParentNotFound {
                parent,
                description,
            },
            rmapi::CreateDocumentError::Unavailable(hash) => {
                Self::Unavailable { hash, description }
            }
            other => unknown_account(other),
        }
    }
}

impl From<rmapi::CreateError<TransportError>> for FfiCreateError {
    fn from(error: rmapi::CreateError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::CreateError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::CreateError::ParentNotFound { parent } => Self::ParentNotFound {
                parent,
                description,
            },
            other => unknown_account(other),
        }
    }
}

family! {
    /// why a push of a file read through a client failed
    FfiPushError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the account no longer lists the item
        NotFound { id: ItemId },
        /// the account's copy of the file changed since the read, and the item is now at
        /// `current`
        HashChanged { current: FfiRef },
        /// the document does not list a page whose file was to be written
        PageNotFound { id: ItemId, page: PageId },
        /// a `.content`'s edits could not be merged onto the account's newer copy
        ContentMerge { error: crate::files::FfiContentMergeError },
        /// a page's edits could not be merged onto the account's newer copy
        PageMerge { error: crate::page::FfiMergeError },
        /// a file of the push was read through another client
        OtherClient {},
        /// the push lists two copies of one file of an item
        FileTwice { id: ItemId, file: crate::raw::FfiFileName },
        /// a template's `.metadata` and its definition each give it a different new name
        TwoNames { id: ItemId },
    }
}

account_family!(FfiPushError);

family! {
    /// why a pull of a file read through a client failed
    FfiPullError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the account no longer lists the item
        NotFound { id: ItemId },
        /// a `.content`'s edits could not be merged onto the account's newer copy
        ContentMerge { error: crate::files::FfiContentMergeError },
        /// a page's edits could not be merged onto the account's newer copy
        PageMerge { error: crate::page::FfiMergeError },
        /// a file of the pull was read through another client
        OtherClient {},
        /// the pull lists two copies of one file of an item
        FileTwice { id: ItemId, file: crate::raw::FfiFileName },
    }
}

account_family!(FfiPullError);

impl From<rmapi::PullError<TransportError>> for FfiPullError {
    fn from(error: rmapi::PullError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::PullError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::PullError::NotFound(id) => Self::NotFound { id, description },
            rmapi::PullError::Merge(rmapi::FileMergeError::Content(error)) => Self::ContentMerge {
                error: error.into(),
                description,
            },
            rmapi::PullError::Merge(rmapi::FileMergeError::Page(error)) => Self::PageMerge {
                error: error.into(),
                description,
            },
            other => unknown_account(other),
        }
    }
}

impl From<rmapi::AddError> for FfiPullError {
    fn from(error: rmapi::AddError) -> Self {
        let description = report(&error);
        match error {
            rmapi::AddError::OtherClient => Self::OtherClient { description },
            rmapi::AddError::FileTwice { id, file } => Self::FileTwice {
                file: crate::raw::FfiFileName::of(id, &file),
                id,
                description,
            },
            other => unknown_account(other),
        }
    }
}

impl<K: rmapi::kind::Kind> From<rmapi::PushError<TransportError, K>> for FfiPushError
where
    ItemRef<K>: Crossing,
{
    fn from(error: rmapi::PushError<TransportError, K>) -> Self {
        let description = report(&error);
        match error {
            rmapi::PushError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::PushError::NotFound(id) => Self::NotFound { id, description },
            rmapi::PushError::HashChanged { current } => Self::HashChanged {
                current: current.crossing(),
                description,
            },
            rmapi::PushError::PageNotFound { id, page } => Self::PageNotFound {
                id,
                page,
                description,
            },
            rmapi::PushError::Merge(rmapi::FileMergeError::Content(error)) => Self::ContentMerge {
                error: error.into(),
                description,
            },
            rmapi::PushError::Merge(rmapi::FileMergeError::Page(error)) => Self::PageMerge {
                error: error.into(),
                description,
            },
            rmapi::PushError::TwoNames { id } => Self::TwoNames { id, description },
            other => unknown_account(other),
        }
    }
}

impl From<rmapi::AddError> for FfiPushError {
    fn from(error: rmapi::AddError) -> Self {
        let description = report(&error);
        match error {
            rmapi::AddError::OtherClient => Self::OtherClient { description },
            rmapi::AddError::FileTwice { id, file } => Self::FileTwice {
                file: crate::raw::FfiFileName::of(id, &file),
                id,
                description,
            },
            other => unknown_account(other),
        }
    }
}

family! {
    /// why a read of one page's files failed
    FfiPageError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the document has no such page
        PageNotFound { id: ItemId, page: PageId },
    }
}

account_family!(FfiPageError);

impl From<rmapi::PageError<TransportError>> for FfiPageError {
    fn from(error: rmapi::PageError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::PageError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::PageError::PageNotFound { id, page } => Self::PageNotFound {
                id,
                page,
                description,
            },
            other => unknown_account(other),
        }
    }
}

family! {
    /// why an EPUB's page ids could not be set to a count
    FfiPageCountError {
        /// the document's files could not be listed
        Account { error: FfiAccountError },
        /// the document's page ids cannot be set to a count
        Edit { error: crate::files::FfiContentEditError },
    }
}

account_family!(FfiPageCountError);

impl From<rmapi::PageCountError<TransportError>> for FfiPageCountError {
    fn from(error: rmapi::PageCountError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::PageCountError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::PageCountError::Edit(error) => Self::Edit {
                error: error.into(),
                description,
            },
            other => unknown_account(other),
        }
    }
}

family! {
    /// why a page to edit could not be read
    FfiOpenPageError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the client already holds a copy of the page
        AlreadyOpen { id: ItemId, page: PageId },
        /// the document has no such page
        PageNotFound { id: ItemId, page: PageId },
    }
}

account_family!(FfiOpenPageError);

impl From<rmapi::OpenPageError<TransportError>> for FfiOpenPageError {
    fn from(error: rmapi::OpenPageError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::OpenPageError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::OpenPageError::AlreadyOpen(open) => already_open(&open, description),
            rmapi::OpenPageError::PageNotFound { id, page } => Self::PageNotFound {
                id,
                page,
                description,
            },
            other => unknown_account(other),
        }
    }
}

const fn already_open(open: &AlreadyOpen, description: String) -> FfiOpenPageError {
    FfiOpenPageError::AlreadyOpen {
        id: open.id,
        page: open.page,
        description,
    }
}

family! {
    /// why the pages of a document to edit could not be read
    FfiAllPagesError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the client already holds a copy of one of the pages
        AlreadyOpen { id: ItemId, page: PageId },
    }
}

account_family!(FfiAllPagesError);

impl From<rmapi::AllPagesError<TransportError>> for FfiAllPagesError {
    fn from(error: rmapi::AllPagesError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::AllPagesError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::AllPagesError::AlreadyOpen(open) => Self::AlreadyOpen {
                id: open.id,
                page: open.page,
                description,
            },
            other => unknown_account(other),
        }
    }
}

family! {
    /// why a write of pages' files failed
    FfiPutPageError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the document changed since the reference was read
        HashChanged { current: FfiRef },
        /// the account lists no such document
        NotFound { id: ItemId },
        /// the document has none of these pages
        PagesNotFound { id: ItemId, pages: Vec<PageId> },
        /// a page's file was listed twice, before anything was read
        FileTwice { id: ItemId, file: crate::raw::FfiFileName },
    }
}

account_family!(FfiPutPageError);

impl FfiPutPageError {
    /// `error`, a page listed twice as the file of it that `file` names
    pub(crate) fn of(
        error: rmapi::PutPageError<TransportError>,
        file: fn(PageId) -> rmapi::files::FileName,
    ) -> Self {
        if let rmapi::PutPageError::PageTwice { id, page } = error {
            Self::FileTwice {
                file: crate::raw::FfiFileName::of(id, &file(page)),
                id,
                description: report(&error),
            }
        } else {
            error.into()
        }
    }
}

impl From<rmapi::PutPageError<TransportError>> for FfiPutPageError {
    fn from(error: rmapi::PutPageError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::PutPageError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::PutPageError::HashChanged { current } => Self::HashChanged {
                current: current.crossing(),
                description,
            },
            rmapi::PutPageError::NotFound(id) => Self::NotFound { id, description },
            rmapi::PutPageError::PagesNotFound { id, pages } => Self::PagesNotFound {
                id,
                pages,
                description,
            },
            other => unknown_account(other),
        }
    }
}

family! {
    /// why a document's pdf or epub could not be read
    FfiBodyError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the document has no body of the kind asked for
        NoBody { id: ItemId, kind: Option<crate::files::FfiBodyKind> },
    }
}

account_family!(FfiBodyError);

impl From<rmapi::BodyError<TransportError>> for FfiBodyError {
    fn from(error: rmapi::BodyError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::BodyError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::BodyError::NoBody { id, kind } => Self::NoBody {
                id,
                kind: kind.map(Into::into),
                description,
            },
            other => unknown_account(other),
        }
    }
}

family! {
    /// why an archive could not be read
    FfiArchiveError {
        /// the archive's `.metadata` cannot be read
        Metadata {},
        /// a file is named for another item than the archive's
        MisnamedFile { id: String, path: String },
        /// a `.metadata` is not at the top of the archive
        NestedMetadata { path: String },
        /// the archive has no `.metadata`
        NoMetadata {},
        /// the archive holds a folder or a template
        NotADocument { kind: FfiItemKind },
        /// the archive unpacks to more than the limit
        TooLarge { limit: u64 },
        /// the archive is not a zip that can be read
        Unreadable {},
        /// a file's name cannot be used
        UnusableName { path: String },
    }
}

impl From<rmapi::ArchiveError> for FfiArchiveError {
    fn from(error: rmapi::ArchiveError) -> Self {
        let description = report(&error);
        match error {
            rmapi::ArchiveError::Metadata(_) => Self::Metadata { description },
            rmapi::ArchiveError::MisnamedFile { id, path } => Self::MisnamedFile {
                id,
                path,
                description,
            },
            rmapi::ArchiveError::NestedMetadata { path } => {
                Self::NestedMetadata { path, description }
            }
            rmapi::ArchiveError::NoMetadata => Self::NoMetadata { description },
            rmapi::ArchiveError::NotADocument { kind } => Self::NotADocument {
                kind: kind.into(),
                description,
            },
            rmapi::ArchiveError::TooLarge { limit } => Self::TooLarge { limit, description },
            rmapi::ArchiveError::UnusableName { path } => Self::UnusableName { path, description },
            _ => Self::Unreadable { description },
        }
    }
}

family! {
    /// why an archive could not be imported
    FfiImportError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the archive could not be read
        Archive { error: FfiArchiveError },
        /// the parent the archive names is not a folder
        ParentNotAFolder { id: ItemId, parent: ItemId },
        /// the parent the archive names does not exist
        ParentNotFound { id: ItemId, parent: ItemId },
    }
}

account_family!(FfiImportError);

impl From<rmapi::ImportError<TransportError>> for FfiImportError {
    fn from(error: rmapi::ImportError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::ImportError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            rmapi::ImportError::Archive(error) => Self::Archive {
                error: error.into(),
                description,
            },
            rmapi::ImportError::ParentNotAFolder { id, parent } => Self::ParentNotAFolder {
                id,
                parent,
                description,
            },
            rmapi::ImportError::ParentNotFound { id, parent } => Self::ParentNotFound {
                id,
                parent,
                description,
            },
            other => unknown_account(other),
        }
    }
}

family! {
    /// why an archive could not be made
    FfiExportError {
        /// a request failed
        Account { error: FfiAccountError },
        /// the archive could not be written
        Unwritable {},
    }
}

account_family!(FfiExportError);

impl From<rmapi::ExportError<TransportError>> for FfiExportError {
    fn from(error: rmapi::ExportError<TransportError>) -> Self {
        let description = report(&error);
        match error {
            rmapi::ExportError::Account(error) => Self::Account {
                error: error.into(),
                description,
            },
            _ => Self::Unwritable { description },
        }
    }
}

family! {
    /// a session token issued to another device than the client's
    FfiOtherDeviceError {
        /// the token names another device
        OtherDevice { expected: rmapi::DeviceId, found: rmapi::DeviceId },
    }
}

impl From<rmapi::OtherDevice> for FfiOtherDeviceError {
    fn from(error: rmapi::OtherDevice) -> Self {
        Self::OtherDevice {
            description: report(&error),
            expected: error.expected,
            found: error.found,
        }
    }
}
