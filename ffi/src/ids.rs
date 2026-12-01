//! the ids, hashes, tokens and references
//!
//! An id, hash or token crosses as its text, and a reference as its id, hash and kind.

use crate::error::FfiParseError;
use rmapi::files::page::InstallId;
use rmapi::raw::Generation;
use rmapi::{
    AccountId, DeviceId, DeviceToken, DocumentRef, FileHash, FolderRef, ItemId, ItemKind, ItemRef,
    PageId, SessionToken, TemplateRef, TypedRef,
};

uniffi::custom_type!(ItemId, String, {
    remote,
    lower: |id| id.to_string(),
    try_lift: |text| Ok(ItemId::parse(&text)?),
});

uniffi::custom_type!(PageId, String, {
    remote,
    lower: |id| id.to_string(),
    try_lift: |text| Ok(PageId::parse(&text)?),
});

uniffi::custom_type!(InstallId, String, {
    remote,
    lower: |id| id.to_string(),
    try_lift: |text| Ok(InstallId::parse(&text)?),
});

uniffi::custom_type!(FileHash, String, {
    remote,
    lower: |hash| hash.to_string(),
    try_lift: |text| Ok(FileHash::parse(&text)?),
});

uniffi::custom_type!(DeviceId, String, {
    remote,
    lower: |id| id.as_str().to_owned(),
    try_lift: |text| Ok(DeviceId::new(&text)),
});

uniffi::custom_type!(AccountId, String, {
    remote,
    lower: |id| id.as_str().to_owned(),
    try_lift: |text| Ok(AccountId::new(&text)),
});

uniffi::custom_type!(DeviceToken, String, {
    remote,
    lower: |token| token.into_inner(),
    try_lift: |text| Ok(DeviceToken::parse(text)?),
});

uniffi::custom_type!(SessionToken, String, {
    remote,
    lower: |token| token.into_inner(),
    try_lift: |text| Ok(SessionToken::parse(text)?),
});

uniffi::custom_type!(Generation, u64, {
    remote,
    lower: |generation| generation.to_raw(),
    try_lift: |raw| Ok(Generation::from_raw(raw)),
});

/// what kind an item is
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiItemKind {
    /// a document
    Document,
    /// a folder
    Folder,
    /// a template
    Template,
}

impl From<ItemKind> for FfiItemKind {
    fn from(kind: ItemKind) -> Self {
        match kind {
            ItemKind::Document => Self::Document,
            ItemKind::Folder => Self::Folder,
            _ => Self::Template,
        }
    }
}

impl From<FfiItemKind> for ItemKind {
    fn from(kind: FfiItemKind) -> Self {
        match kind {
            FfiItemKind::Document => Self::Document,
            FfiItemKind::Folder => Self::Folder,
            FfiItemKind::Template => Self::Template,
        }
    }
}

/// a reference: an item's id, the hash of the state it was read at, and its kind when the
/// core read or checked it
///
/// The host makes a reference of a kind only from one the core gave, so the kind is not
/// checked again.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiRef {
    /// the item's id
    pub id: ItemId,
    /// the hash of its state
    pub hash: FileHash,
    /// its kind, if the core read or checked it
    pub kind: Option<FfiItemKind>,
}

/// the error of a reference of another kind than a call takes, which the host's types rule out
#[derive(Debug, Clone, Copy)]
pub(crate) struct WrongKind;

impl FfiRef {
    /// the reference with its kind
    pub(crate) fn typed(item: TypedRef) -> Self {
        Self {
            id: item.id(),
            hash: item.hash(),
            kind: Some(item.kind().into()),
        }
    }

    /// the reference with `kind`, the kind of the reference it came from
    pub(crate) const fn kinded<K: rmapi::kind::Kind>(
        item: ItemRef<K>,
        kind: Option<FfiItemKind>,
    ) -> Self {
        Self {
            id: item.id(),
            hash: item.hash(),
            kind,
        }
    }

    /// the reference with no kind known
    pub(crate) const fn any<K: rmapi::kind::Kind>(item: ItemRef<K>) -> Self {
        Self::kinded(item, None)
    }

    /// the reference, its kind set aside
    pub(crate) const fn untyped(self) -> ItemRef {
        ItemRef::new(self.id, self.hash)
    }

    /// the reference as one of kind `K`, if it is of `kind`
    fn of_kind<K: rmapi::kind::Kind>(self, kind: FfiItemKind) -> Result<ItemRef<K>, WrongKind> {
        if self.kind == Some(kind) {
            Ok(ItemRef::from_raw(self.id, self.hash))
        } else {
            Err(WrongKind)
        }
    }

    /// the document reference
    pub(crate) fn document(self) -> Result<DocumentRef, WrongKind> {
        self.of_kind(FfiItemKind::Document)
    }

    /// the folder reference
    pub(crate) fn folder(self) -> Result<FolderRef, WrongKind> {
        self.of_kind(FfiItemKind::Folder)
    }

    /// the template reference
    pub(crate) fn template(self) -> Result<TemplateRef, WrongKind> {
        self.of_kind(FfiItemKind::Template)
    }
}

/// parse a lower-case hyphenated uuid as an item id
///
/// # Errors
/// `FfiParseError::Id` for other text.
#[uniffi::export]
pub fn parse_item_id(text: String) -> Result<ItemId, FfiParseError> {
    Ok(ItemId::parse(&text)?)
}

/// parse a lower-case hyphenated uuid as a page id
///
/// # Errors
/// `FfiParseError::Id` for other text.
#[uniffi::export]
pub fn parse_page_id(text: String) -> Result<PageId, FfiParseError> {
    Ok(PageId::parse(&text)?)
}

/// parse a hyphenated uuid as an install id
///
/// # Errors
/// `FfiParseError::Id` for other text.
#[uniffi::export]
pub fn parse_install_id(text: String) -> Result<InstallId, FfiParseError> {
    Ok(InstallId::parse(&text)?)
}

/// a new item id, drawn at random
#[uniffi::export]
#[must_use]
pub fn mint_item_id() -> ItemId {
    ItemId::mint()
}

/// a new page id, drawn at random
#[uniffi::export]
#[must_use]
pub fn mint_page_id() -> PageId {
    PageId::mint()
}

/// a new install id, drawn at random
#[uniffi::export]
#[must_use]
pub fn mint_install_id() -> InstallId {
    InstallId::mint()
}

/// parse a 64-character lower-case hex digest
///
/// # Errors
/// `FfiParseError::Hash` for other text.
#[uniffi::export]
pub fn parse_file_hash(text: String) -> Result<FileHash, FfiParseError> {
    Ok(FileHash::parse(&text)?)
}

/// the SHA-256 of `bytes`
#[uniffi::export]
#[must_use]
pub fn file_hash_of(bytes: crate::bytes::Bytes) -> FileHash {
    FileHash::of(&bytes.0)
}

/// check that a device token is a jwt
///
/// # Errors
/// A `FfiParseError::Token*` variant for text that is not one.
#[uniffi::export]
pub fn parse_device_token(text: String) -> Result<DeviceToken, FfiParseError> {
    Ok(DeviceToken::parse(text)?)
}

/// check that a session token is a jwt that names its device
///
/// # Errors
/// A `FfiParseError::Token*` variant for text that is not one.
#[uniffi::export]
pub fn parse_session_token(text: String) -> Result<SessionToken, FfiParseError> {
    Ok(SessionToken::parse(text)?)
}

/// the device a session token was issued to
#[uniffi::export]
#[must_use]
pub fn session_device(token: SessionToken) -> DeviceId {
    token.device_id().clone()
}

/// the id a device token's device registered under
#[uniffi::export]
#[must_use]
pub fn device_token_device(token: DeviceToken) -> DeviceId {
    token.device_id().clone()
}

/// the account a device token's device is registered to
#[uniffi::export]
#[must_use]
pub fn device_account(token: DeviceToken) -> AccountId {
    token.account().clone()
}

/// an account's id as a file or database name: the hex SHA-256 of the id
#[uniffi::export]
#[must_use]
pub fn account_storage_name(account: AccountId) -> String {
    account.storage_name().to_owned()
}

/// check that a connect code is eight characters
///
/// # Errors
/// `FfiParseError::ConnectCode` for one of another length.
#[uniffi::export]
pub fn check_connect_code(text: String) -> Result<(), FfiParseError> {
    rmapi::ConnectCode::parse(&text)?;
    Ok(())
}
