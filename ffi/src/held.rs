//! a file object's value: a file on its own, or one read through the client and held with it
//!
//! A file read through the client is the core's `ClientFile`, which holds the client, the
//! item's reference and the file, and reads as the file. A push, pull or put takes the value
//! out for its run, leaving a copy to read and refusing edits, and puts it back on every path,
//! a failed or dropped run included.

use std::ops::Deref;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use rmapi::ItemId;
use rmapi::files::{
    DocumentContent, FileName, FileRole, FolderContent, Metadata, PageData, PageHighlights,
    PageMetadata, Template, TemplateContent,
};
use rmapi::{
    ClientFile, ClientHighlights, ClientMetadata, ClientPageData, ClientPageMetadata,
    ClientTemplate, kind,
};

use crate::client::CoreClient;
use crate::ids::{FfiItemKind, FfiRef};

/// the client a held file holds
pub(crate) type Shared = Arc<CoreClient>;

/// a file read through the client, as the core holds it
pub(crate) trait Held: Send + 'static {
    /// the file
    type File: Clone + Send + 'static;

    /// the file, to read
    fn file(&self) -> &Self::File;

    /// the file, to edit
    fn file_mut(&mut self) -> &mut Self::File;

    /// the item's reference, of `kind`
    fn reference(&self, kind: Option<FfiItemKind>) -> FfiRef;

    /// the item's id, and the file's name in it
    fn name(&self) -> (ItemId, FileName);
}

/// implement `Held` for each `ClientFile` type and the file it holds
macro_rules! held_files {
    ($($held:ty => $file:ty, $name:expr),* $(,)?) => {
        $(
            impl Held for $held {
                type File = $file;

                fn file(&self) -> &$file {
                    self
                }

                fn file_mut(&mut self) -> &mut $file {
                    self
                }

                fn reference(&self, kind: Option<FfiItemKind>) -> FfiRef {
                    FfiRef::kinded(self.item(), kind)
                }

                fn name(&self) -> (ItemId, FileName) {
                    let name: fn(&$held) -> FileName = $name;
                    (self.item().id(), name(self))
                }
            }
        )*
    };
}

held_files!(
    ClientMetadata<Shared> => Metadata, |_| FileName::Role(FileRole::Metadata),
    ClientFile<Shared, DocumentContent, kind::Document> => DocumentContent,
        |_| FileName::Role(FileRole::Content),
    ClientFile<Shared, FolderContent, kind::Folder> => FolderContent,
        |_| FileName::Role(FileRole::Content),
    ClientFile<Shared, TemplateContent, kind::Template> => TemplateContent,
        |_| FileName::Role(FileRole::Content),
    ClientTemplate<Shared> => Template, |_| FileName::Role(FileRole::Template),
    ClientPageData<Shared> => PageData, |_| FileName::Role(FileRole::PageData),
    ClientPageMetadata<Shared> => PageMetadata, |held| FileName::PageMetadata(held.id()),
    ClientHighlights<Shared> => PageHighlights, |held| FileName::Highlights(held.id()),
);

/// what a push, pull or into-inner of a file read through the client found
#[derive(Debug, Clone, Copy, uniffi::Enum)]
pub enum FfiHeldRun {
    /// it ran
    Ran {
        /// the item's reference after it
        item: FfiRef,
    },
    /// a push, pull or put of the file is running
    Running,
    /// the file is no longer held with its client
    NotHeld,
}

/// where a file object's value is
enum Slot<H: Held> {
    /// a file on its own
    Plain(H::File),
    /// a file read through the client, with the kind of the reference it was read at
    Held(H, Option<FfiItemKind>),
    /// out for a push, pull or put: a copy to read meanwhile, and the item's reference if held
    Lent(H::File, Option<FfiRef>),
}

/// what a push, pull or put took out of a slot
enum Out<H: Held> {
    /// a file on its own
    Plain(H::File),
    /// a file read through the client
    Held(H, Option<FfiItemKind>),
}

/// a file object's value behind a lock
pub(crate) struct Holder<H: Held>(Mutex<Slot<H>>);

impl<H: Held> Holder<H> {
    /// hold `file`, on its own
    pub(crate) const fn plain(file: H::File) -> Self {
        Self(Mutex::new(Slot::Plain(file)))
    }

    /// hold `file`, read through the client at a reference of `kind`
    pub(crate) const fn held(file: H, kind: Option<FfiItemKind>) -> Self {
        Self(Mutex::new(Slot::Held(file, kind)))
    }

    /// the slot, locked
    fn slot(&self) -> MutexGuard<'_, Slot<H>> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// the file, to read
    pub(crate) fn read(&self) -> FileRef<'_, H> {
        FileRef(self.slot())
    }

    /// the file, to edit, or `None` while a push, pull or put has it
    pub(crate) fn edit(&self) -> Option<FileMut<'_, H>> {
        let slot = self.slot();
        (!matches!(*slot, Slot::Lent(..))).then_some(FileMut(slot))
    }

    /// the item's reference, if the file was read through the client
    pub(crate) fn reference(&self) -> Option<FfiRef> {
        match &*self.slot() {
            Slot::Plain(_) => None,
            Slot::Held(held, kind) => Some(held.reference(*kind)),
            Slot::Lent(_, reference) => *reference,
        }
    }

    /// let the file go from its client, to hold on its own, giving the item's reference
    pub(crate) fn let_go(&self) -> FfiHeldRun {
        let mut slot = self.slot();
        let (file, item) = match &*slot {
            Slot::Held(held, kind) => (held.file().clone(), held.reference(*kind)),
            Slot::Lent(..) => return FfiHeldRun::Running,
            Slot::Plain(_) => return FfiHeldRun::NotHeld,
        };
        *slot = Slot::Plain(file);
        FfiHeldRun::Ran { item }
    }

    /// the value, out for a run, or `None` while another run has it
    fn take_out(&self) -> Option<Out<H>> {
        let mut slot = self.slot();
        let lent = match &*slot {
            Slot::Plain(file) => Slot::Lent(file.clone(), None),
            Slot::Held(held, kind) => Slot::Lent(held.file().clone(), Some(held.reference(*kind))),
            Slot::Lent(..) => return None,
        };
        Some(match std::mem::replace(&mut *slot, lent) {
            Slot::Plain(file) | Slot::Lent(file, _) => Out::Plain(file),
            Slot::Held(held, kind) => Out::Held(held, kind),
        })
    }

    /// put back what `take_out` took
    fn put_back(&self, out: Out<H>) {
        *self.slot() = match out {
            Out::Plain(file) => Slot::Plain(file),
            Out::Held(held, kind) => Slot::Held(held, kind),
        };
    }
}

impl<H: Held> std::fmt::Debug for Holder<H> {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let state = match &*self.slot() {
            Slot::Plain(_) => "plain",
            Slot::Held(..) => "held",
            Slot::Lent(..) => "lent",
        };
        formatter.debug_tuple("Holder").field(&state).finish()
    }
}

/// a file object's value, to read
pub(crate) struct FileRef<'holder, H: Held>(MutexGuard<'holder, Slot<H>>);

impl<H: Held> Deref for FileRef<'_, H> {
    type Target = H::File;

    fn deref(&self) -> &H::File {
        match &*self.0 {
            Slot::Plain(file) | Slot::Lent(file, _) => file,
            Slot::Held(held, _) => held.file(),
        }
    }
}

/// a file object's value, to edit; never made while a run has it
pub(crate) struct FileMut<'holder, H: Held>(MutexGuard<'holder, Slot<H>>);

impl<H: Held> Deref for FileMut<'_, H> {
    type Target = H::File;

    fn deref(&self) -> &H::File {
        match &*self.0 {
            Slot::Plain(file) | Slot::Lent(file, _) => file,
            Slot::Held(held, _) => held.file(),
        }
    }
}

impl<H: Held> std::ops::DerefMut for FileMut<'_, H> {
    fn deref_mut(&mut self) -> &mut H::File {
        match &mut *self.0 {
            Slot::Plain(file) | Slot::Lent(file, _) => file,
            Slot::Held(held, _) => held.file_mut(),
        }
    }
}

/// what holds a file object's value
pub(crate) trait Owner {
    /// the file as read through the client
    type Held: Held;

    /// the value's holder
    fn holder(&self) -> &Holder<Self::Held>;
}

/// the value `owner` holds, out until the guard drops, or `None` while another run has it
///
/// `owner` is a reference for a run of one call, or an `Arc` for a run on another thread.
pub(crate) fn take<P: Deref<Target: Owner>>(owner: P) -> Option<Taken<P>> {
    let out = owner.holder().take_out()?;
    Some(Taken {
        owner,
        out: Some(out),
    })
}

/// a file object's value out for a run, put back when this drops
pub(crate) struct Taken<P: Deref<Target: Owner>> {
    /// where it goes back to
    owner: P,
    /// the value, until it goes back
    out: Option<Out<HeldOf<P>>>,
}

/// the file read through the client that `P` holds
type HeldOf<P> = <<P as Deref>::Target as Owner>::Held;

impl<P: Deref<Target: Owner>> Taken<P> {
    /// the file
    pub(crate) fn file(&self) -> Option<&<HeldOf<P> as Held>::File> {
        match self.out.as_ref()? {
            Out::Plain(file) => Some(file),
            Out::Held(held, _) => Some(held.file()),
        }
    }

    /// the file, to replace with what a put wrote
    pub(crate) fn file_mut(&mut self) -> Option<&mut <HeldOf<P> as Held>::File> {
        match self.out.as_mut()? {
            Out::Plain(file) => Some(file),
            Out::Held(held, _) => Some(held.file_mut()),
        }
    }

    /// the file read through the client, and the kind of its reference, if it was
    pub(crate) fn held(&mut self) -> Option<(&mut HeldOf<P>, Option<FfiItemKind>)> {
        match self.out.as_mut()? {
            Out::Plain(_) => None,
            Out::Held(held, kind) => Some((held, *kind)),
        }
    }
}

impl<P: Deref<Target: Owner>> Drop for Taken<P> {
    fn drop(&mut self) {
        if let Some(out) = self.out.take() {
            self.owner.holder().put_back(out);
        }
    }
}
