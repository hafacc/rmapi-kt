//! the parts of a merge failure: the ids, sequences and parts it names, and the author and
//! resolve failures inside it

use rmapi::files::AuthorUuid;
use rmapi::files::page::blocks::{CrdtId, Sequence};
use rmapi::files::page::{AuthorError, MergePart, ResolveError};
use rmapi::library::ContentConflict;

use crate::error::family;

/// the id of a node or item in a page, made of an author number and that author's counter
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiCrdtId {
    /// the author's number in the page's author table
    pub author: u8,
    /// the author's counter
    pub counter: u64,
}

impl From<CrdtId> for FfiCrdtId {
    fn from(id: CrdtId) -> Self {
        Self {
            author: id.author,
            counter: id.counter,
        }
    }
}

/// the sequence a merge or resolve failure is in
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiSequence {
    /// the items of a scene tree node
    Node {
        /// the node
        id: FfiCrdtId,
    },
    /// the characters of the typed text
    Text,
}

impl From<Sequence> for FfiSequence {
    fn from(sequence: Sequence) -> Self {
        match sequence {
            Sequence::Node(id) => Self::Node { id: id.into() },
            Sequence::Text => Self::Text,
        }
    }
}

/// a part of a page that must be the same on both sides of a merge
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiMergePart {
    /// the file header
    Header,
    /// the bytes after the last block
    Trailing,
    /// the author table block's header or unread bytes
    AuthorIds,
    /// the migration info block
    MigrationInfo,
    /// the page info block's header or unread bytes
    PageInfo,
    /// the scene info block's header or unread bytes
    SceneInfo,
    /// the scene tree entry for a node
    SceneTree {
        /// the node
        node: FfiCrdtId,
    },
    /// the tree node block for a node
    TreeNode {
        /// the node
        node: FfiCrdtId,
    },
    /// the typed text block's id or header
    Text,
    /// the block of an erased item
    Item {
        /// the sequence
        sequence: FfiSequence,
        /// the item
        item: FfiCrdtId,
    },
    /// the blocks the core cannot read
    Unknown,
}

impl FfiMergePart {
    /// `part`, or `None` for a part a newer core added
    pub(crate) fn of(part: MergePart) -> Option<Self> {
        Some(match part {
            MergePart::Header => Self::Header,
            MergePart::Trailing => Self::Trailing,
            MergePart::AuthorIds => Self::AuthorIds,
            MergePart::MigrationInfo => Self::MigrationInfo,
            MergePart::PageInfo => Self::PageInfo,
            MergePart::SceneInfo => Self::SceneInfo,
            MergePart::SceneTree(node) => Self::SceneTree { node: node.into() },
            MergePart::TreeNode(node) => Self::TreeNode { node: node.into() },
            MergePart::Text => Self::Text,
            MergePart::Item { sequence, item } => Self::Item {
                sequence: sequence.into(),
                item: item.into(),
            },
            MergePart::Unknown => Self::Unknown,
            _ => return None,
        })
    }
}

family! {
    /// why two author tables cannot be combined, the core's `AuthorError`
    FfiAuthorError {
        /// one table gives a number to two uuids, or a uuid two numbers
        Damaged { author: u16 },
        /// the two tables give one uuid different author numbers
        Moved { uuid: String },
        /// every author number a file can name is taken
        Full {},
        /// an author would move to another number in a file with ids that cannot be read
        Unmovable { author: u16 },
        /// a failure a newer core added
        Other {},
    }
}

impl From<&AuthorError> for FfiAuthorError {
    fn from(error: &AuthorError) -> Self {
        let description = error.to_string();
        match error {
            AuthorError::Damaged { author } => Self::Damaged {
                author: *author,
                description,
            },
            AuthorError::Moved { uuid } => Self::Moved {
                uuid: uuid_text(uuid),
                description,
            },
            AuthorError::Full => Self::Full { description },
            AuthorError::Unmovable { author } => Self::Unmovable {
                author: *author,
                description,
            },
            _ => Self::Other { description },
        }
    }
}

/// an author's uuid as its author table writes it
fn uuid_text(uuid: &AuthorUuid) -> String {
    match uuid {
        AuthorUuid::Id(id) => id.to_string(),
        AuthorUuid::Other(text) => text.to_string(),
    }
}

family! {
    /// why a page could not be resolved, the core's `ResolveError`
    FfiResolveError {
        /// an item names a neighbor that is not in its sequence
        MissingNeighbor { sequence: FfiSequence, item: FfiCrdtId, neighbor: FfiCrdtId },
        /// two items in one sequence have the same id
        DuplicateItem { sequence: FfiSequence, item: FfiCrdtId },
        /// the items' neighbors contradict each other
        Cycle { sequence: FfiSequence },
        /// a node contains itself
        NestedCycle { node: FfiCrdtId },
        /// two shown items place one node
        NodePlacedTwice { node: FfiCrdtId },
        /// a node is nested deeper than a page may nest
        NestedTooDeep { node: FfiCrdtId },
        /// the typed text shows more characters than a page may
        TextTooLong {},
        /// a failure a newer core added
        Other {},
    }
}

impl From<&ResolveError> for FfiResolveError {
    fn from(error: &ResolveError) -> Self {
        let description = error.to_string();
        match *error {
            ResolveError::MissingNeighbor {
                sequence,
                item,
                neighbor,
            } => Self::MissingNeighbor {
                sequence: sequence.into(),
                item: item.into(),
                neighbor: neighbor.into(),
                description,
            },
            ResolveError::DuplicateItem { sequence, item } => Self::DuplicateItem {
                sequence: sequence.into(),
                item: item.into(),
                description,
            },
            ResolveError::Cycle { sequence } => Self::Cycle {
                sequence: sequence.into(),
                description,
            },
            ResolveError::NestedCycle { node } => Self::NestedCycle {
                node: node.into(),
                description,
            },
            ResolveError::NodePlacedTwice { node } => Self::NodePlacedTwice {
                node: node.into(),
                description,
            },
            ResolveError::NestedTooDeep { node } => Self::NestedTooDeep {
                node: node.into(),
                description,
            },
            ResolveError::TextTooLong => Self::TextTooLong { description },
            _ => Self::Other { description },
        }
    }
}

family! {
    /// why a `.content` did not merge with the account's copy, the core's `ContentConflict`
    FfiContentConflict {
        /// the `cPages` author tables cannot be combined
        Authors { error: FfiAuthorError },
        /// the sides are different kinds of item
        Kinds {},
        /// the merge is not a `.content` the core reads
        Unreadable {},
        /// a failure a newer core added
        Other {},
    }
}

impl From<&ContentConflict> for FfiContentConflict {
    fn from(conflict: &ContentConflict) -> Self {
        let description = conflict.to_string();
        match conflict {
            ContentConflict::Authors(error) => Self::Authors {
                error: error.into(),
                description,
            },
            ContentConflict::Kinds => Self::Kinds { description },
            ContentConflict::Unreadable => Self::Unreadable { description },
            _ => Self::Other { description },
        }
    }
}
