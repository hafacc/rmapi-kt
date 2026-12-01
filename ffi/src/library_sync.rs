//! what a sync reports: its progress, its outcome, and the library's status

use std::sync::Arc;

use rmapi::library::{
    ConflictReason, DocumentFile, EditableFile, FetchProgress, FileConflict, LostChange, LostEdit,
    LostReason, OverwrittenFields, RootBackup, SendProgress, SyncFailure, SyncFailureKind,
    SyncOutcome, SyncProgress, SyncReport, SyncStatus,
};
use rmapi::raw::Generation;
use rmapi::{FileHash, ItemId, PageId};

use crate::conflict::{FfiContentConflict, FfiResolveError};
use crate::files::FfiParent;
use crate::library_error::FfiCopyError;
use crate::page::FfiMergeError;

/// a library's version, which only that library understands
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiLibraryVersion {
    /// the stamp of the library it is a version of
    pub stamp: u32,
    /// the version within that library
    pub number: u64,
}

impl From<rmapi::library::LibraryVersion> for FfiLibraryVersion {
    fn from(version: rmapi::library::LibraryVersion) -> Self {
        let (stamp, number) = version.to_raw();
        Self { stamp, number }
    }
}

impl From<FfiLibraryVersion> for rmapi::library::LibraryVersion {
    fn from(version: FfiLibraryVersion) -> Self {
        Self::from_raw((version.stamp, version.number))
    }
}

/// the progress a sync reports as it runs
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiSyncProgress {
    /// reading the account
    Fetching {
        /// the number of items read or skipped so far
        loaded: u64,
        /// the number of items in the account
        total: u64,
        /// the number of items at a state this device has not seen
        discovered: u64,
        /// the item just read or skipped, for the progress that follows its read
        last: Option<ItemId>,
    },
    /// sending queued edits
    Sending {
        /// the number of files sent so far
        sent: u64,
        /// the number of files the write sends
        total: u64,
        /// the size in bytes of the files sent so far
        sent_bytes: u64,
        /// the size in bytes of the files the write sends
        total_bytes: u64,
    },
}

impl From<&FetchProgress> for FfiSyncProgress {
    fn from(progress: &FetchProgress) -> Self {
        Self::Fetching {
            loaded: progress.loaded as u64,
            total: progress.total as u64,
            discovered: progress.discovered as u64,
            last: progress.last,
        }
    }
}

impl From<&SendProgress> for FfiSyncProgress {
    fn from(progress: &SendProgress) -> Self {
        Self::Sending {
            sent: progress.sent as u64,
            total: progress.total as u64,
            sent_bytes: progress.sent_bytes,
            total_bytes: progress.total_bytes,
        }
    }
}

impl From<SyncProgress> for FfiSyncProgress {
    fn from(progress: SyncProgress) -> Self {
        match progress {
            SyncProgress::Sending(sending) => (&sending).into(),
            SyncProgress::Fetching(fetching) => (&fetching).into(),
            // a phase a newer core added, which reads as no fetch made yet
            _ => Self::Fetching {
                loaded: 0,
                total: 0,
                discovered: 0,
                last: None,
            },
        }
    }
}

/// what hears a sync's progress
#[uniffi::export(with_foreign)]
pub trait FfiSyncListener: Send + Sync {
    /// the sync has come this far
    fn on_progress(&self, progress: FfiSyncProgress);
}

/// call `listener`, if there is one, with each step of a sync
pub(crate) fn hearing(
    listener: Option<Arc<dyn FfiSyncListener>>,
) -> impl FnMut(SyncProgress) + Send {
    move |progress| {
        if let Some(listener) = &listener {
            listener.on_progress(progress.into());
        }
    }
}

/// what a caller can do about a failed sync
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiSyncFailureKind {
    /// the account could not be reached
    Offline,
    /// the account refused the session and it could not be renewed
    Unauthorized,
    /// another failure that syncing again later may get past
    Transient,
    /// a failure that syncing again will meet again
    Other,
}

/// the last sync that failed
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiSyncFailure {
    /// the time it failed, in epoch milliseconds
    pub at: u64,
    /// the error's message and those of its causes
    pub message: String,
    /// what a caller can do about it
    pub kind: FfiSyncFailureKind,
}

impl From<SyncFailure> for FfiSyncFailure {
    fn from(failure: SyncFailure) -> Self {
        Self {
            at: failure.at,
            kind: match failure.kind {
                SyncFailureKind::Offline => FfiSyncFailureKind::Offline,
                SyncFailureKind::Unauthorized => FfiSyncFailureKind::Unauthorized,
                SyncFailureKind::Transient => FfiSyncFailureKind::Transient,
                _ => FfiSyncFailureKind::Other,
            },
            message: failure.message,
        }
    }
}

/// what the library's syncs are doing
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiSyncStatus {
    /// the number of syncs in flight
    pub active: u64,
    /// the progress of the running fetch, as `Fetching`
    pub fetching: Option<FfiSyncProgress>,
    /// the progress of the running write, as `Sending`
    pub sending: Option<FfiSyncProgress>,
    /// the last sync that failed, cleared when one succeeds
    pub last_failure: Option<FfiSyncFailure>,
}

impl From<SyncStatus> for FfiSyncStatus {
    fn from(status: SyncStatus) -> Self {
        Self {
            active: status.active as u64,
            fetching: status.fetching.as_ref().map(Into::into),
            sending: status.sending.as_ref().map(Into::into),
            last_failure: status.last_failure.map(Into::into),
        }
    }
}

/// a root the account had just before a write purged something
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiRootBackup {
    /// the hash of the replaced root
    pub hash: FileHash,
    /// its generation
    pub generation: Generation,
    /// the time it was replaced, in epoch milliseconds
    pub replaced_at: u64,
}

impl From<RootBackup> for FfiRootBackup {
    fn from(backup: RootBackup) -> Self {
        Self {
            hash: backup.hash,
            generation: backup.generation,
            replaced_at: backup.replaced_at,
        }
    }
}

/// a document file the library edits
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiEditableFile {
    /// the `.content` file, which lists the pages
    Content,
    /// the `.rm` file of a page
    Page {
        /// the page
        page: PageId,
    },
    /// a template's definition, its `.template`
    Template,
}

impl From<EditableFile> for FfiEditableFile {
    fn from(file: EditableFile) -> Self {
        match file {
            EditableFile::Page(page) => Self::Page { page },
            EditableFile::Template => Self::Template,
            _ => Self::Content,
        }
    }
}

impl From<FfiEditableFile> for EditableFile {
    fn from(file: FfiEditableFile) -> Self {
        match file {
            FfiEditableFile::Content => Self::Content,
            FfiEditableFile::Page { page } => Self::Page(page),
            FfiEditableFile::Template => Self::Template,
        }
    }
}

/// why a file's local edits were not sent
#[derive(Debug, Clone, uniffi::Enum)]
pub enum FfiConflictReason {
    /// the page could not be merged with the account's copy
    Page {
        /// why
        error: FfiMergeError,
    },
    /// the merged page does not resolve
    Unresolved {
        /// why
        error: FfiResolveError,
    },
    /// the `.content` could not be merged with the account's copy
    Content {
        /// why
        conflict: FfiContentConflict,
    },
    /// the account no longer has the document
    Purged,
    /// the document no longer lists the page
    PageDeleted,
    /// the local copy the edits build on could not be read
    Unreadable {
        /// why
        error: FfiCopyError,
    },
    /// another device purged the document, and a file needed to put it back was not found
    Unrecoverable,
    /// the account's copy is not a page or `.content` this crate edits
    AccountUnreadable,
    /// a reason this version does not know
    Other {
        /// the core's message
        description: String,
    },
}

impl From<&ConflictReason> for FfiConflictReason {
    fn from(reason: &ConflictReason) -> Self {
        match reason {
            ConflictReason::Page(error) => Self::Page {
                error: error.clone().into(),
            },
            ConflictReason::Unresolved(error) => Self::Unresolved {
                error: error.into(),
            },
            ConflictReason::Content(conflict) => Self::Content {
                conflict: conflict.into(),
            },
            ConflictReason::Purged => Self::Purged,
            ConflictReason::PageDeleted => Self::PageDeleted,
            ConflictReason::Unreadable(error) => Self::Unreadable {
                error: error.clone().into(),
            },
            ConflictReason::Unrecoverable => Self::Unrecoverable,
            ConflictReason::AccountUnreadable => Self::AccountUnreadable,
            other => Self::Other {
                description: other.to_string(),
            },
        }
    }
}

/// a document file whose local edits were not sent
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiFileConflict {
    /// the document
    pub id: ItemId,
    /// the file
    pub file: FfiEditableFile,
    /// why its edits were not sent
    pub reason: FfiConflictReason,
    /// the hash of the copy the edits build on
    pub hash: FileHash,
}

impl From<&FileConflict> for FfiFileConflict {
    fn from(conflict: &FileConflict) -> Self {
        Self {
            id: conflict.id(),
            file: conflict.file().into(),
            reason: conflict.reason().into(),
            hash: conflict.hash(),
        }
    }
}

/// a document file a sync merged with the account's copy
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiDocumentFile {
    /// the document
    pub id: ItemId,
    /// the file
    pub file: FfiEditableFile,
}

impl From<&DocumentFile> for FfiDocumentFile {
    fn from(file: &DocumentFile) -> Self {
        Self {
            id: file.id(),
            file: file.file().into(),
        }
    }
}

/// the fields of an item's `.content` where the account's change won over this device's
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiOverwrittenFields {
    /// the item
    pub id: ItemId,
    /// the names of the fields
    pub fields: Vec<String>,
}

impl From<&OverwrittenFields> for FfiOverwrittenFields {
    fn from(fields: &OverwrittenFields) -> Self {
        Self {
            id: fields.id(),
            fields: fields.fields().iter().map(ToOwned::to_owned).collect(),
        }
    }
}

/// an edit that was lost, or what overruled it
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiLostChange {
    /// the item was created
    Created,
    /// the item was renamed
    Renamed {
        /// the name
        name: String,
    },
    /// the item was moved
    Moved {
        /// where to
        parent: FfiParent,
    },
    /// the item was starred or unstarred
    Starred {
        /// whether starred
        starred: bool,
    },
    /// the last-opened page was set
    LastOpened {
        /// the place of the page in the page order
        page: u32,
    },
    /// the item was purged
    Purged,
}

impl From<LostChange<'_>> for FfiLostChange {
    fn from(change: LostChange<'_>) -> Self {
        match change {
            LostChange::Created => Self::Created,
            LostChange::Renamed(name) => Self::Renamed {
                name: name.to_owned(),
            },
            LostChange::Moved(parent) => Self::Moved {
                parent: parent.into(),
            },
            LostChange::Starred(starred) => Self::Starred { starred },
            LostChange::LastOpened(page) => Self::LastOpened { page },
            _ => Self::Purged,
        }
    }
}

/// why an edit was lost
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiLostReason {
    /// a later change elsewhere won
    Overruled,
    /// the item was purged elsewhere
    Purged,
    /// the item was restored elsewhere
    Restored,
    /// the item was moved out of a folder purged here
    MovedOut,
    /// a folder in between was purged elsewhere
    FolderPurged,
    /// the document's body was not found
    NoBody,
    /// another device purged the document and it could not be put back
    Unrecoverable,
}

impl From<LostReason> for FfiLostReason {
    fn from(reason: LostReason) -> Self {
        match reason {
            LostReason::Overruled => Self::Overruled,
            LostReason::Purged => Self::Purged,
            LostReason::Restored => Self::Restored,
            LostReason::MovedOut => Self::MovedOut,
            LostReason::FolderPurged => Self::FolderPurged,
            LostReason::NoBody => Self::NoBody,
            // a reason a newer core added, which reads as the item lost for good
            LostReason::Unrecoverable | _ => Self::Unrecoverable,
        }
    }
}

/// an edit a sync did not make as asked
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiLostEdit {
    /// the item
    pub id: ItemId,
    /// the edit
    pub change: FfiLostChange,
    /// why it was lost
    pub reason: FfiLostReason,
    /// the change that won over it, for `Overruled`
    pub overruled_by: Option<FfiLostChange>,
}

impl From<&LostEdit> for FfiLostEdit {
    fn from(edit: &LostEdit) -> Self {
        Self {
            id: edit.id(),
            change: edit.change().into(),
            reason: edit.reason().into(),
            overruled_by: edit.overruled_by().map(Into::into),
        }
    }
}

/// what a sync found besides the edits it sent
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiSyncReport {
    /// the number of items at a state this device had not seen
    pub discovered: u64,
    /// the edits that did not go as asked
    pub lost_edits: Vec<FfiLostEdit>,
    /// the items an edit named that the account no longer has
    pub not_found: Vec<ItemId>,
    /// the root a write that purged something replaced
    pub replaced_root: Option<FfiRootBackup>,
    /// the items the account holds in a form the library cannot read
    pub skipped: Vec<ItemId>,
    /// the files whose local edits were merged with the account's copy
    pub merged: Vec<FfiDocumentFile>,
    /// the files whose local edits were not sent
    pub conflicts: Vec<FfiFileConflict>,
    /// the `.content` fields where the account's change won
    pub overwritten: Vec<FfiOverwrittenFields>,
    /// the documents another device purged that were put back for their unsent edits
    pub recovered: Vec<ItemId>,
}

impl From<&SyncReport> for FfiSyncReport {
    fn from(report: &SyncReport) -> Self {
        Self {
            discovered: report.discovered() as u64,
            lost_edits: report.lost_edits().iter().map(Into::into).collect(),
            not_found: report.not_found().to_vec(),
            replaced_root: report.replaced_root().map(Into::into),
            skipped: report.skipped().to_vec(),
            merged: report.merged().iter().map(Into::into).collect(),
            conflicts: report.conflicts().iter().map(Into::into).collect(),
            overwritten: report.overwritten().iter().map(Into::into).collect(),
            recovered: report.recovered().to_vec(),
        }
    }
}

/// the outcome of a sync
#[derive(Debug, Clone, uniffi::Enum)]
pub enum FfiSyncOutcome {
    /// nothing needed sending
    UpToDate {
        /// what else the sync found
        report: FfiSyncReport,
    },
    /// the queued edits were sent
    Synced {
        /// the number of edits sent
        sent: u64,
        /// the number of races lost on the way
        retries: u32,
        /// the number of passes run
        passes: u32,
        /// what else the sync found
        report: FfiSyncReport,
    },
    /// another client kept writing first, and the edits are still queued
    Contended {
        /// the number of races lost
        retries: u32,
        /// what else the sync found
        report: FfiSyncReport,
    },
}

impl From<SyncOutcome> for FfiSyncOutcome {
    fn from(outcome: SyncOutcome) -> Self {
        match &outcome {
            SyncOutcome::Synced {
                sent,
                retries,
                passes,
                report,
            } => Self::Synced {
                sent: *sent as u64,
                retries: *retries,
                passes: *passes,
                report: report.into(),
            },
            SyncOutcome::Contended { retries, report } => Self::Contended {
                retries: *retries,
                report: report.into(),
            },
            _ => Self::UpToDate {
                report: outcome.report().into(),
            },
        }
    }
}
