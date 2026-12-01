//! the files of an item: `.metadata`, `.content`, templates and page files
//!
//! A file with recorded edits is an object holding the core's value behind a lock, with a
//! getter and a setter per field. A field of nested plain data crosses as JSON, which the
//! host reads into its own types, and a value the file spells as text crosses as that text.
//! While a put holds a file, each edit is refused: a setter returns `false`, or `None` for
//! one that returns a value, and edits nothing.

use std::sync::Arc;

use rmapi::files::page::DeviceModel;
use rmapi::files::{
    AnyContentMergeError, BackgroundFilter, ContentEditError, ContentField, ContentMergeError,
    CoverPage, CustomZoom, DocumentContent, DocumentEditError, FolderContent, Metadata,
    Orientation, PageData, PageHighlights, PageIdSeed, PageList, PageMetadata, PagePosition,
    Template, TemplateContent, TextAlignment, Zoom,
};
use rmapi::{
    ClientContent, ClientHighlights, ClientMetadata, ClientPageData, ClientPageMetadata,
    ClientTemplate, DocumentKind, ItemId, PageId, Parent, kind,
};
use serde::Serialize;
use serde::de::DeserializeOwned;

use crate::bytes::Bytes;
use crate::error::{FfiParseError, FfiPullError, FfiPushError, Kinded as _, family, parse_failure};
use crate::held::{FfiHeldRun, FileMut, FileRef, Held as _, Holder, Owner, Shared, Taken};
use crate::ids::{FfiItemKind, FfiRef};

/// the kind of a document's body
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiBodyKind {
    /// a pdf
    Pdf,
    /// an epub
    Epub,
}

impl From<rmapi::BodyKind> for FfiBodyKind {
    fn from(kind: rmapi::BodyKind) -> Self {
        match kind {
            rmapi::BodyKind::Epub => Self::Epub,
            _ => Self::Pdf,
        }
    }
}

impl From<FfiBodyKind> for rmapi::BodyKind {
    fn from(kind: FfiBodyKind) -> Self {
        match kind {
            FfiBodyKind::Pdf => Self::Pdf,
            FfiBodyKind::Epub => Self::Epub,
        }
    }
}

/// the kind of a document
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiDocumentKind {
    /// an epub
    Epub,
    /// a pdf
    Pdf,
    /// a notebook drawn on the device
    Notebook,
}

impl From<FfiDocumentKind> for DocumentKind {
    fn from(kind: FfiDocumentKind) -> Self {
        match kind {
            FfiDocumentKind::Epub => Self::Epub,
            FfiDocumentKind::Pdf => Self::Pdf,
            FfiDocumentKind::Notebook => Self::Notebook,
        }
    }
}

impl From<DocumentKind> for FfiDocumentKind {
    fn from(kind: DocumentKind) -> Self {
        match kind {
            DocumentKind::Epub => Self::Epub,
            DocumentKind::Pdf => Self::Pdf,
            _ => Self::Notebook,
        }
    }
}

/// a tablet model, whose screen a new page is drawn for
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiDeviceModel {
    /// reMarkable 1, `RM100`
    Rm100,
    /// reMarkable 2, `RM110`
    Rm110,
    /// reMarkable Paper Pro, `RM02A`
    Rm02a,
    /// reMarkable Paper Pro Move, `RM03A`
    Rm03a,
    /// reMarkable Paper Pure, `RM102`
    Rm102,
}

impl From<FfiDeviceModel> for DeviceModel {
    fn from(model: FfiDeviceModel) -> Self {
        match model {
            FfiDeviceModel::Rm100 => Self::Rm100,
            FfiDeviceModel::Rm102 => Self::Rm102,
            FfiDeviceModel::Rm110 => Self::Rm110,
            FfiDeviceModel::Rm02a => Self::Rm02a,
            FfiDeviceModel::Rm03a => Self::Rm03a,
        }
    }
}

impl From<DeviceModel> for FfiDeviceModel {
    fn from(model: DeviceModel) -> Self {
        match model {
            DeviceModel::Rm100 => Self::Rm100,
            DeviceModel::Rm102 => Self::Rm102,
            DeviceModel::Rm02a => Self::Rm02a,
            DeviceModel::Rm03a => Self::Rm03a,
            _ => Self::Rm110,
        }
    }
}

/// where an item is
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiParent {
    /// the top level of the account
    Root,
    /// the trash
    Trash,
    /// a folder
    Folder {
        /// the folder's id
        id: ItemId,
    },
}

impl From<Parent> for FfiParent {
    fn from(parent: Parent) -> Self {
        match parent {
            Parent::Trash => Self::Trash,
            Parent::Folder(id) => Self::Folder { id },
            Parent::Root => Self::Root,
        }
    }
}

/// `value` as JSON text
pub(crate) fn json<T: Serialize + ?Sized>(value: &T) -> String {
    serde_json::to_string(value).unwrap_or_default()
}

/// JSON text read as `T`
///
/// # Errors
/// `FfiParseError::Invalid` for text that is not a `T`.
pub(crate) fn from_json<T: DeserializeOwned>(text: &str) -> Result<T, FfiParseError> {
    serde_json::from_str(text).map_err(|error| parse_failure(&error))
}

/// a value a file spells as `text`, such as an orientation, keeping text it has no name for
pub(crate) fn spelled<T: DeserializeOwned>(text: String) -> T {
    #[expect(
        clippy::expect_used,
        reason = "every such type reads any text, keeping what it has no name for"
    )]
    serde_json::from_value(serde_json::Value::String(text)).expect("any text reads as the value")
}

/// the indexes into `page_list`'s pages of those not deleted, in the order the tablet shows them
///
/// # Errors
/// `FfiParseError::Invalid` if `page_list` is not a page list's JSON.
#[uniffi::export]
pub fn page_list_order(page_list: String) -> Result<Vec<u32>, FfiParseError> {
    let page_list: PageList = from_json(&page_list)?;
    Ok(page_list
        .ordered()
        .filter_map(|entry| {
            let index = page_list
                .pages
                .iter()
                .position(|page| std::ptr::eq(page, entry))?;
            u32::try_from(index).ok()
        })
        .collect())
}

/// the time a file is read at: `read_at`, or now
fn read_time(read_at: Option<u64>) -> u64 {
    read_at.unwrap_or_else(rmapi::now_millis)
}

/// declare an object that holds one of the core's file values behind a lock, on its own or
/// read through the client as `$held`
///
/// `wrap_held` makes one read through the client, `lock` lends the value to read, `edit` lends
/// it to edit unless a run has it, and `take` hands a push, pull or put the value until its
/// guard drops.
macro_rules! held {
    ($(#[$doc:meta])* $name:ident($inner:ty, $held:ty)) => {
        $(#[$doc])*
        #[derive(Debug, uniffi::Object)]
        pub struct $name(Holder<$held>);

        impl $name {
            /// hold `value`, read through the client at a reference of `kind`
            pub(crate) fn wrap_held(value: $held, kind: Option<FfiItemKind>) -> Arc<Self> {
                Arc::new(Self(Holder::held(value, kind)))
            }

            /// the value, to read
            pub(crate) fn lock(&self) -> FileRef<'_, $held> {
                self.0.read()
            }

            /// the value, to edit, or `None` while a run has it
            pub(crate) fn edit(&self) -> Option<FileMut<'_, $held>> {
                self.0.edit()
            }

            /// the value, out for a push, pull or put until the guard drops, or `None` while
            /// another run has it
            pub(crate) fn take(&self) -> Option<Taken<&Self>> {
                crate::held::take(self)
            }
        }

        impl Owner for $name {
            type Held = $held;

            fn holder(&self) -> &Holder<$held> {
                &self.0
            }
        }

        #[uniffi::export]
        impl $name {
            /// the item's reference, as of the read or the last push or pull, or `None` for a
            /// file on its own
            pub fn held_item(&self) -> Option<FfiRef> {
                self.0.reference()
            }

            /// push the file, read through the client, as the core's `ClientFile::push` does,
            /// giving the item's new reference
            ///
            /// # Errors
            /// `FfiPushError` as the core's push fails; the file and its reference are then left
            /// as they were.
            #[expect(
                clippy::result_large_err,
                reason = "an error crosses to the host by value, so a box would only add a step"
            )]
            pub async fn push(
                &self,
                on_conflict: crate::client::FfiOnConflict,
            ) -> Result<FfiHeldRun, FfiPushError> {
                let Some(mut taken) = self.take() else {
                    return Ok(FfiHeldRun::Running);
                };
                let Some((held, kind)) = taken.held() else {
                    return Ok(FfiHeldRun::NotHeld);
                };
                held.push(on_conflict.into())
                    .await
                    .map_err(|error| FfiPushError::from(error).kinded(kind))?;
                Ok(FfiHeldRun::Ran {
                    item: held.reference(kind),
                })
            }

            /// merge the file's edits onto the account's copy, as the core's `ClientFile::pull`
            /// does, giving the item's reference as the account lists it now
            ///
            /// # Errors
            /// `FfiPullError` as the core's pull fails; the file and its reference are then left
            /// as they were.
            #[expect(
                clippy::result_large_err,
                reason = "an error crosses to the host by value, so a box would only add a step"
            )]
            pub async fn pull(&self) -> Result<FfiHeldRun, FfiPullError> {
                let Some(mut taken) = self.take() else {
                    return Ok(FfiHeldRun::Running);
                };
                let Some((held, kind)) = taken.held() else {
                    return Ok(FfiHeldRun::NotHeld);
                };
                held.pull().await?;
                Ok(FfiHeldRun::Ran {
                    item: held.reference(kind),
                })
            }

            /// let the file go from its client, to hold on its own, as the core's
            /// `ClientFile::into_inner` does, giving the item's reference
            pub fn into_inner(&self) -> FfiHeldRun {
                self.0.let_go()
            }
        }
    };
}

/// export the calls every file with recorded edits has, which a host also holds on its own,
/// as the core's `$inner`
macro_rules! recorded {
    ($name:ident($inner:ty)) => {
        impl $name {
            /// hold `value` on its own
            pub(crate) fn wrap(value: $inner) -> Arc<Self> {
                Arc::new(Self(Holder::plain(value)))
            }

            /// a copy of the value
            pub(crate) fn get(&self) -> $inner {
                self.lock().clone()
            }
        }

        #[uniffi::export]
        impl $name {
            /// whether an edit changes the file from the version as read
            pub fn has_edits(&self) -> bool {
                self.lock().has_edits()
            }

            /// the file with its edits made, as the account holds it
            pub fn to_bytes(&self) -> Bytes {
                Bytes::of(self.lock().to_bytes())
            }

            /// a copy of the file, its edits included
            pub fn copy(&self) -> Arc<Self> {
                Self::wrap(self.get())
            }
        }
    };
}

/// export the calls of a file that keeps the keys it does not read
macro_rules! extras {
    ($($name:ident),* $(,)?) => {
        $(
        #[uniffi::export]
        impl $name {
            /// every key the core does not read, as a JSON object
            pub fn extra(&self) -> String {
                json(self.lock().extra())
            }

            /// set the key `key` of the file to the JSON `value`, where a key the core reads
            /// sets its field and any other is kept in `extra`
            ///
            /// # Errors
            /// `FfiParseError::Invalid` if `value` is not JSON, or not a value of the field
            /// `key` names; the file is then left as it was.
            pub fn set_extra(&self, key: String, value: String) -> Result<bool, FfiParseError> {
                let value: serde_json::Value = from_json(&value)?;
                let Some(mut file) = self.edit() else {
                    return Ok(false);
                };
                file.set_extra(key, value)
                    .map_err(|error| parse_failure(&error))?;
                Ok(true)
            }

            /// remove the key `key` of the file, where a key the core reads clears its field
            ///
            /// # Errors
            /// `FfiParseError::Invalid` if `key` names a field the file must have; the file is
            /// then left as it was.
            pub fn remove_extra(&self, key: String) -> Result<bool, FfiParseError> {
                let Some(mut file) = self.edit() else {
                    return Ok(false);
                };
                file.remove_extra(&key)
                    .map_err(|error| parse_failure(&error))?;
                Ok(true)
            }
        }
        )*
    };
}

held!(
    /// an item's `.metadata`
    FfiMetadata(Metadata, ClientMetadata<Shared>)
);
held!(
    /// a document's `.content`
    FfiDocumentContent(DocumentContent, ClientContent<Shared, kind::Document>)
);
held!(
    /// a folder's `.content`
    FfiFolderContent(FolderContent, ClientContent<Shared, kind::Folder>)
);
held!(
    /// a template's `.content`
    FfiTemplateContent(TemplateContent, ClientContent<Shared, kind::Template>)
);
held!(
    /// a template's `.template` file
    FfiTemplate(Template, ClientTemplate<Shared>)
);
held!(
    /// a document's `.pagedata`
    FfiPageData(PageData, ClientPageData<Shared>)
);
held!(
    /// a page's metadata file
    FfiPageMetadata(PageMetadata, ClientPageMetadata<Shared>)
);
held!(
    /// a page's highlights file
    FfiPageHighlights(PageHighlights, ClientHighlights<Shared>)
);

recorded!(FfiMetadata(Metadata));
recorded!(FfiDocumentContent(DocumentContent));
recorded!(FfiFolderContent(FolderContent));
recorded!(FfiTemplateContent(TemplateContent));
recorded!(FfiTemplate(Template));
recorded!(FfiPageData(PageData));
recorded!(FfiPageMetadata(PageMetadata));
recorded!(FfiPageHighlights(PageHighlights));
extras!(
    FfiMetadata,
    FfiDocumentContent,
    FfiFolderContent,
    FfiTemplateContent,
    FfiTemplate,
    FfiPageMetadata,
    FfiPageHighlights,
);

/// export `merge` for file objects whose core merge fails with `$error`
macro_rules! merge_fallible {
    ($($name:ident: $error:ty),* $(,)?) => {
        $(
            #[uniffi::export]
            impl $name {
                /// put this file's edits on `newer`, a later version of the same file, and
                /// hold that, as the core's `merge` does, returning the fields both changed;
                /// `None` while a run has the file
                ///
                /// # Errors
                /// The file's own merge error; the file is then left as it was.
                pub fn merge(&self, newer: Arc<Self>) -> Result<Option<Vec<String>>, $error> {
                    let newer = newer.get();
                    let Some(mut file) = self.edit() else {
                        return Ok(None);
                    };
                    let overwritten = file.merge(&newer)?;
                    Ok(Some(overwritten.iter().map(ToOwned::to_owned).collect()))
                }
            }
        )*
    };
}

merge_fallible!(
    FfiDocumentContent: FfiContentMergeError,
    FfiFolderContent: FfiContentMergeError,
    FfiTemplateContent: FfiContentMergeError,
);

/// export `merge` for file objects whose core merge cannot fail
macro_rules! merge_infallible {
    ($($name:ident),* $(,)?) => {
        $(
            #[uniffi::export]
            impl $name {
                /// put this file's edits on `newer`, a later version of the same file, and
                /// hold that, as the core's `merge` does, returning the fields both changed;
                /// `None` while a run has the file
                pub fn merge(&self, newer: Arc<Self>) -> Option<Vec<String>> {
                    let newer = newer.get();
                    let overwritten = self.edit()?.merge(&newer);
                    Some(overwritten.iter().map(ToOwned::to_owned).collect())
                }
            }
        )*
    };
}

merge_infallible!(
    FfiMetadata,
    FfiTemplate,
    FfiPageData,
    FfiPageMetadata,
    FfiPageHighlights,
);

#[uniffi::export]
impl FfiDocumentContent {
    /// set an EPUB's page ids to `count`, as the core's `ClientContent::set_page_count` does;
    /// `false` while a run has the file or for a file on its own
    ///
    /// # Errors
    /// `FfiPageCountError::Account` if the item's file list could not be read, and `Edit` if
    /// the document has a PDF, is not an EPUB, or has `cPages`; the file is then left as it
    /// was.
    pub async fn set_page_count(
        &self,
        count: u32,
    ) -> Result<bool, crate::error::FfiPageCountError> {
        let Some(mut taken) = self.take() else {
            return Ok(false);
        };
        let Some((held, _)) = taken.held() else {
            return Ok(false);
        };
        held.set_page_count(count).await?;
        Ok(true)
    }
}

#[uniffi::export]
impl FfiPageData {
    /// the `.pagedata` that names `templates`, one per page in order
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if a name holds a newline.
    #[uniffi::constructor]
    pub fn create(templates: Vec<String>) -> Result<Arc<Self>, FfiParseError> {
        PageData::new(templates)
            .map(Self::wrap)
            .map_err(|error| parse_failure(&error))
    }

    /// read a `.pagedata`
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `bytes` are not text.
    #[uniffi::constructor]
    pub fn parse(bytes: Bytes) -> Result<Arc<Self>, FfiParseError> {
        PageData::read(&bytes.0)
            .map(Self::wrap)
            .map_err(|error| parse_failure(&error))
    }

    /// the template name of each page
    pub fn templates(&self) -> Vec<String> {
        self.lock().templates().map(ToOwned::to_owned).collect()
    }

    /// set the template name of the page at `index`, where one past the last page adds a page;
    /// `false` while a run has the file
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `name` holds a newline or `index` is more than one past the
    /// last page; the file is then left as it was.
    pub fn set_template(&self, index: u32, name: String) -> Result<bool, FfiParseError> {
        let Some(mut file) = self.edit() else {
            return Ok(false);
        };
        file.set_template(index as usize, name)
            .map_err(|error| parse_failure(&error))?;
        Ok(true)
    }

    /// set the template name of each page; `false` while a run has the file
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if a name holds a newline; the file is then left as it was.
    pub fn set_templates(&self, templates: Vec<String>) -> Result<bool, FfiParseError> {
        let Some(mut file) = self.edit() else {
            return Ok(false);
        };
        file.set_templates(templates)
            .map_err(|error| parse_failure(&error))?;
        Ok(true)
    }
}

#[uniffi::export]
impl FfiPageMetadata {
    /// the metadata of a page with the layers `layers`, a JSON array of layers
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `layers` is not one.
    #[uniffi::constructor]
    pub fn create(layers: String) -> Result<Arc<Self>, FfiParseError> {
        Ok(Self::wrap(PageMetadata::new(from_json(&layers)?)))
    }

    /// read a page's metadata file
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `bytes` are not one.
    #[uniffi::constructor]
    pub fn parse(bytes: Bytes) -> Result<Arc<Self>, FfiParseError> {
        PageMetadata::parse(&bytes.0)
            .map(Self::wrap)
            .map_err(|error| parse_failure(&error))
    }

    /// the page's layers, as a JSON array
    pub fn layers(&self) -> String {
        json(self.lock().layers())
    }

    /// set the layer at `index` to the JSON `layer`, where an index past the last layer adds
    /// it at the end; `false` while a run has the file
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `layer` is not a layer.
    pub fn set_layer(&self, index: u32, layer: String) -> Result<bool, FfiParseError> {
        let layer = from_json(&layer)?;
        let Some(mut file) = self.edit() else {
            return Ok(false);
        };
        file.set_layer(index as usize, layer);
        Ok(true)
    }

    /// set every layer to the JSON array `layers`; `false` while a run has the file
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `layers` is not an array of layers.
    pub fn set_layers(&self, layers: String) -> Result<bool, FfiParseError> {
        let layers = from_json(&layers)?;
        let Some(mut file) = self.edit() else {
            return Ok(false);
        };
        file.set_layers(layers);
        Ok(true)
    }
}

#[uniffi::export]
impl FfiPageHighlights {
    /// the highlights file of a page with none
    #[uniffi::constructor]
    #[must_use]
    pub fn create() -> Arc<Self> {
        Self::wrap(PageHighlights::default())
    }

    /// read a page's highlights file
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `bytes` are not one.
    #[uniffi::constructor]
    pub fn parse(bytes: Bytes) -> Result<Arc<Self>, FfiParseError> {
        PageHighlights::parse(&bytes.0)
            .map(Self::wrap)
            .map_err(|error| parse_failure(&error))
    }

    /// the passages highlighted, each as its fragments, as a JSON array of arrays
    pub fn highlights(&self) -> String {
        json(self.lock().highlights())
    }

    /// add the highlight `highlight`, a JSON array of fragments, unless the file has it;
    /// `false` while a run has the file
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `highlight` is not an array of fragments.
    pub fn add_highlight(&self, highlight: String) -> Result<bool, FfiParseError> {
        let highlight = from_json(&highlight)?;
        let Some(mut file) = self.edit() else {
            return Ok(false);
        };
        file.add_highlight(highlight);
        Ok(true)
    }

    /// remove the highlight `highlight`, a JSON array of fragments; `false` while a run has
    /// the file
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `highlight` is not an array of fragments.
    pub fn remove_highlight(&self, highlight: String) -> Result<bool, FfiParseError> {
        let highlight: Vec<rmapi::files::HighlightFragment> = from_json(&highlight)?;
        let Some(mut file) = self.edit() else {
            return Ok(false);
        };
        file.remove_highlight(&highlight);
        Ok(true)
    }

    /// set every highlight to the JSON `highlights`, an array of arrays of fragments; `false`
    /// while a run has the file
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `highlights` is not such an array.
    pub fn set_highlights(&self, highlights: String) -> Result<bool, FfiParseError> {
        let highlights = from_json(&highlights)?;
        let Some(mut file) = self.edit() else {
            return Ok(false);
        };
        file.set_highlights(highlights);
        Ok(true)
    }
}

/// a page's metadata file, with the page's id
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiPageMetadataFile {
    /// the page
    pub page: PageId,
    /// the file
    pub file: Arc<FfiPageMetadata>,
}

/// a page's highlights file, with the page's id
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiPageHighlightsFile {
    /// the page
    pub page: PageId,
    /// the file
    pub file: Arc<FfiPageHighlights>,
}

#[uniffi::export]
impl FfiMetadata {
    /// read a `.metadata`
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `bytes` are not one.
    #[uniffi::constructor]
    pub fn parse(bytes: Bytes) -> Result<Arc<Self>, FfiParseError> {
        Metadata::parse(&bytes.0)
            .map(Self::wrap)
            .map_err(|error| parse_failure(&error))
    }

    /// the `.metadata` of a new item, made now
    #[uniffi::constructor]
    #[must_use]
    pub fn new_item(name: String, parent: FfiParent, kind: FfiItemKind) -> Arc<Self> {
        let parent = match parent {
            FfiParent::Root => Parent::Root,
            FfiParent::Trash => Parent::Trash,
            FfiParent::Folder { id } => Parent::Folder(id),
        };
        Self::wrap(Metadata::new_item(name, parent, kind.into()))
    }

    /// the name shown for the item
    pub fn name(&self) -> String {
        self.lock().name().to_owned()
    }

    /// where the item is
    pub fn parent(&self) -> FfiParent {
        self.lock().parent().into()
    }

    /// whether the item is starred
    pub fn starred(&self) -> bool {
        self.lock().starred()
    }

    /// the item's kind
    pub fn kind(&self) -> FfiItemKind {
        self.lock().kind().into()
    }

    /// when the item last changed, in epoch milliseconds
    pub fn last_modified(&self) -> u64 {
        self.lock().last_modified()
    }

    /// when the item was made, in epoch milliseconds
    pub fn created_time(&self) -> Option<u64> {
        self.lock().created_time()
    }

    /// when the document was last opened, in epoch milliseconds
    pub fn last_opened(&self) -> Option<u64> {
        self.lock().last_opened()
    }

    /// the page the document was last opened at
    pub fn last_opened_page(&self) -> Option<u32> {
        self.lock().last_opened_page()
    }

    /// the `deleted` flag
    pub fn deleted(&self) -> Option<bool> {
        self.lock().deleted()
    }

    /// the `metadatamodified` flag
    pub fn metadata_modified(&self) -> Option<bool> {
        self.lock().metadata_modified()
    }

    /// the `modified` flag
    pub fn modified(&self) -> Option<bool> {
        self.lock().modified()
    }

    /// the `synced` flag
    pub fn synced(&self) -> Option<bool> {
        self.lock().synced()
    }

    /// the `new` flag
    pub fn is_new(&self) -> Option<bool> {
        self.lock().is_new()
    }

    /// where the item came from
    pub fn source(&self) -> Option<String> {
        self.lock().source().map(ToOwned::to_owned)
    }

    /// the `version` number
    pub fn version(&self) -> Option<i64> {
        self.lock().version()
    }

    /// rename the item
    pub fn set_name(&self, name: String) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_name(name);
            })
            .is_some()
    }

    /// star or unstar the item
    pub fn set_starred(&self, starred: bool) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_starred(starred);
            })
            .is_some()
    }

    /// set when the item last changed, in epoch milliseconds
    pub fn set_last_modified(&self, millis: u64) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_last_modified(millis);
            })
            .is_some()
    }

    /// set when the document was last opened, in epoch milliseconds
    pub fn set_last_opened(&self, millis: Option<u64>) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_last_opened(millis);
            })
            .is_some()
    }

    /// set the page the document was last opened at
    pub fn set_last_opened_page(&self, page: Option<u32>) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_last_opened_page(page);
            })
            .is_some()
    }
}

family! {
    /// why a `.content` edit was refused
    FfiContentEditError {
        /// the document lists no such page, or lists it as deleted
        PageNotFound { page: PageId },
        /// the document has no page list yet
        NoPageList {},
        /// no page index fits between the two neighbors
        NoRoom {},
        /// the page list's author table cannot take another author
        AuthorsFull {},
        /// the page list's author table numbers the install id out of range
        DamagedAuthorTable {},
        /// the page list's counters are used up
        CountersUsedUp {},
        /// the document has a `cPages` page list, which its page ids come from
        HasPageList {},
        /// the page ids list this page more than once
        DuplicatePage { page: PageId },
        /// the document is not an EPUB, whose page count is a layout the device works out
        NotEpub {},
        /// the document has a PDF, which fixes its page count
        HasPdf {},
    }
}

impl From<ContentEditError> for FfiContentEditError {
    fn from(error: ContentEditError) -> Self {
        let description = error.to_string();
        match error {
            ContentEditError::NoPageList => Self::NoPageList { description },
            ContentEditError::NoRoom => Self::NoRoom { description },
            ContentEditError::AuthorsFull => Self::AuthorsFull { description },
            ContentEditError::CountersUsedUp => Self::CountersUsedUp { description },
            ContentEditError::HasPageList => Self::HasPageList { description },
            ContentEditError::DuplicatePage(page) => Self::DuplicatePage { page, description },
            ContentEditError::NotEpub => Self::NotEpub { description },
            ContentEditError::HasPdf => Self::HasPdf { description },
            _ => Self::DamagedAuthorTable { description },
        }
    }
}

impl From<DocumentEditError> for FfiContentEditError {
    fn from(error: DocumentEditError) -> Self {
        match error {
            DocumentEditError::PageNotFound(page) => Self::PageNotFound {
                description: error.to_string(),
                page,
            },
            DocumentEditError::PageList(error) => error.into(),
            _ => Self::DamagedAuthorTable {
                description: error.to_string(),
            },
        }
    }
}

impl From<rmapi::files::PageNotFound> for FfiContentEditError {
    fn from(error: rmapi::files::PageNotFound) -> Self {
        DocumentEditError::from(error).into()
    }
}

family! {
    /// why two `.content` files could not be merged
    FfiContentMergeError {
        /// the two are different kinds of item
        Kinds {},
        /// the `cPages` author tables cannot be combined
        Authors { error: crate::conflict::FfiAuthorError },
        /// the merge is not a `.content` the core reads
        Unreadable {},
    }
}

impl From<ContentMergeError> for FfiContentMergeError {
    fn from(error: ContentMergeError) -> Self {
        let description = error.to_string();
        match error {
            ContentMergeError::Authors(error) => Self::Authors {
                error: (&error).into(),
                description,
            },
            _ => Self::Unreadable { description },
        }
    }
}

impl From<AnyContentMergeError> for FfiContentMergeError {
    fn from(error: AnyContentMergeError) -> Self {
        match error {
            AnyContentMergeError::Merge(error) => error.into(),
            other => Self::Kinds {
                description: other.to_string(),
            },
        }
    }
}

/// the end of a document a page goes at
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiPagePosition {
    /// before every page
    Start,
    /// after every page
    End,
}

impl From<FfiPagePosition> for PagePosition {
    fn from(position: FfiPagePosition) -> Self {
        match position {
            FfiPagePosition::Start => Self::Start,
            FfiPagePosition::End => Self::End,
        }
    }
}

/// a view placed by hand, in the device pixels of the source page
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiCustomZoom {
    /// `screen_height / view_height`
    pub scale: f64,
    /// horizontal offset from the page center
    pub center_x: f64,
    /// distance down from the top of the page
    pub center_y: f64,
    /// the rendered page width
    pub page_width: f64,
    /// the rendered page height
    pub page_height: f64,
    /// the orientation the view was set in, as the file spells it
    pub orientation: String,
}

/// how a document is scaled to the screen
#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum FfiZoom {
    /// fit the whole page on screen
    BestFit,
    /// scale so the page height fills the screen
    FitToHeight,
    /// scale so the page width fills the screen
    FitToWidth,
    /// a view placed by hand
    Custom {
        /// the view
        zoom: FfiCustomZoom,
    },
}

impl From<FfiZoom> for Zoom {
    fn from(zoom: FfiZoom) -> Self {
        match zoom {
            FfiZoom::BestFit => Self::BestFit,
            FfiZoom::FitToHeight => Self::FitToHeight,
            FfiZoom::FitToWidth => Self::FitToWidth,
            FfiZoom::Custom { zoom } => Self::Custom(CustomZoom {
                scale: zoom.scale,
                center_x: zoom.center_x,
                center_y: zoom.center_y,
                page_width: zoom.page_width,
                page_height: zoom.page_height,
                orientation: spelled(zoom.orientation),
            }),
        }
    }
}

impl From<Zoom> for FfiZoom {
    fn from(zoom: Zoom) -> Self {
        match zoom {
            Zoom::FitToHeight => Self::FitToHeight,
            Zoom::FitToWidth => Self::FitToWidth,
            Zoom::Custom(zoom) => Self::Custom {
                zoom: FfiCustomZoom {
                    scale: zoom.scale,
                    center_x: zoom.center_x,
                    center_y: zoom.center_y,
                    page_width: zoom.page_width,
                    page_height: zoom.page_height,
                    orientation: zoom.orientation.as_str().to_owned(),
                },
            },
            // `BestFit`, and a zoom a newer core added, which reads as the device's default
            _ => Self::BestFit,
        }
    }
}

/// the page a document's thumbnail comes from
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiCoverPage {
    /// the page at this place in the page order, counting from zero
    Page {
        /// the place
        index: u32,
    },
    /// the page the reader was last on
    LastVisited,
}

impl From<FfiCoverPage> for CoverPage {
    fn from(cover: FfiCoverPage) -> Self {
        match cover {
            FfiCoverPage::Page { index } => Self::Page(index),
            FfiCoverPage::LastVisited => Self::LastVisited,
        }
    }
}

impl From<CoverPage> for FfiCoverPage {
    fn from(cover: CoverPage) -> Self {
        match cover {
            CoverPage::Page(index) => Self::Page { index },
            CoverPage::LastVisited => Self::LastVisited,
        }
    }
}

/// a field of a document's `.content` and the value to give it
#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum FfiContentField {
    /// the page the thumbnail comes from
    Cover {
        /// the page
        cover: FfiCoverPage,
    },
    /// the font, or empty for the device's own
    FontName {
        /// the font
        name: String,
    },
    /// the line height, or none for the device's own
    LineHeight {
        /// the height
        height: Option<u32>,
    },
    /// the margin in pixels
    Margins {
        /// the margin
        margins: u32,
    },
    /// how the page is laid out, as the file spells it
    Orientation {
        /// the orientation
        orientation: String,
    },
    /// how text is aligned, as the file spells it
    TextAlignment {
        /// the alignment
        alignment: String,
    },
    /// the font size
    TextScale {
        /// the scale
        scale: f64,
    },
    /// how the document is scaled to the screen
    Zoom {
        /// the zoom
        zoom: FfiZoom,
    },
    /// the adaptive contrast filter, as the file spells it
    BackgroundFilter {
        /// the filter
        filter: String,
    },
}

/// set `field` in `content`
pub(crate) fn set_field(content: &mut DocumentContent, field: &FfiContentField) {
    content.set_field(&content_field(field));
}

/// the core's `.content` field of `field`
pub(crate) fn content_field(field: &FfiContentField) -> ContentField<'_> {
    match field {
        FfiContentField::Cover { cover } => ContentField::Cover((*cover).into()),
        FfiContentField::FontName { name } => ContentField::FontName(name),
        FfiContentField::LineHeight { height } => ContentField::LineHeight(*height),
        FfiContentField::Margins { margins } => ContentField::Margins(*margins),
        FfiContentField::Orientation { orientation } => {
            ContentField::Orientation(spelled::<Orientation>(orientation.clone()))
        }
        FfiContentField::TextAlignment { alignment } => {
            ContentField::TextAlignment(spelled::<TextAlignment>(alignment.clone()))
        }
        FfiContentField::TextScale { scale } => ContentField::TextScale(*scale),
        FfiContentField::Zoom { zoom } => ContentField::Zoom(zoom.clone().into()),
        FfiContentField::BackgroundFilter { filter } => {
            ContentField::BackgroundFilter(spelled::<BackgroundFilter>(filter.clone()))
        }
    }
}

#[uniffi::export]
impl FfiDocumentContent {
    /// read a document's `.content`, as of `read_at` in epoch milliseconds, or now
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `bytes` are not one.
    #[uniffi::constructor]
    pub fn parse(bytes: Bytes, read_at: Option<u64>) -> Result<Arc<Self>, FfiParseError> {
        DocumentContent::parse(&bytes.0, read_time(read_at), PageIdSeed::random())
            .map(Self::wrap)
            .map_err(|error| parse_failure(&error))
    }

    /// the `.content` of an empty document of `kind`, with the device's defaults
    #[uniffi::constructor]
    #[must_use]
    pub fn create(kind: FfiDocumentKind) -> Arc<Self> {
        Self::wrap(DocumentContent::new(kind.into(), PageIdSeed::random()))
    }

    /// what kind of document it is
    pub fn file_type(&self) -> FfiDocumentKind {
        self.lock().file_type().into()
    }

    /// the page the thumbnail comes from, or `None` for a number that names no page
    pub fn cover(&self) -> Option<FfiCoverPage> {
        self.lock().cover().map(Into::into)
    }

    /// the title, authors, publisher and publication date, as JSON
    pub fn book_info(&self) -> String {
        json(self.lock().book_info())
    }

    /// the extra metadata, as a JSON object
    pub fn extra_metadata(&self) -> String {
        json(self.lock().extra_metadata())
    }

    /// the font, or empty for the device's own
    pub fn font_name(&self) -> String {
        self.lock().font_name().to_owned()
    }

    /// the line height, or `None` for the device's own
    pub fn line_height(&self) -> Option<u32> {
        self.lock().line_height()
    }

    /// how the page is laid out, as the file spells it
    pub fn orientation(&self) -> String {
        self.lock().orientation().as_str().to_owned()
    }

    /// the number of pages
    pub fn page_count(&self) -> i64 {
        self.lock().page_count()
    }

    /// how text is aligned, as the file spells it
    pub fn text_alignment(&self) -> String {
        self.lock().text_alignment().as_str().to_owned()
    }

    /// the font size
    pub fn text_scale(&self) -> f64 {
        self.lock().text_scale()
    }

    /// the margin in pixels, or `None` if the file has none or a number that is not one
    pub fn margins(&self) -> Option<u32> {
        self.lock().margins()
    }

    /// the tags, as JSON
    pub fn tags(&self) -> Option<String> {
        self.lock().tags().map(json)
    }

    /// the page tags, as JSON
    pub fn page_tags(&self) -> Option<String> {
        self.lock().page_tags().map(json)
    }

    /// the format version
    pub fn format_version(&self) -> Option<i64> {
        self.lock().format_version()
    }

    /// the page the document was last opened at
    pub fn last_opened_page(&self) -> Option<u32> {
        self.lock().last_opened_page()
    }

    /// the number of pages of the source document
    pub fn original_page_count(&self) -> Option<i64> {
        self.lock().original_page_count()
    }

    /// the `pages` list of older files, which may be null
    pub fn pages(&self) -> Option<Vec<PageId>> {
        match self.lock().pages()? {
            rmapi::files::Nullable::Value(pages) => Some(pages.clone()),
            rmapi::files::Nullable::Null => None,
        }
    }

    /// for each page of `pages`, the page of the PDF or EPUB it shows, or `None` for a page
    /// added
    pub fn redirection_page_map(&self) -> Option<Vec<Option<u32>>> {
        self.lock().redirection_page_map().map(Iterator::collect)
    }

    /// the size of the files, as the file has it
    pub fn size_in_bytes(&self) -> Option<String> {
        self.lock().size_in_bytes().map(ToOwned::to_owned)
    }

    /// the `dummyDocument` flag
    pub fn dummy_document(&self) -> Option<bool> {
        self.lock().dummy_document()
    }

    /// how the document is scaled to the screen, or `None` if the file does not say or says
    /// it in a way the core does not read
    pub fn zoom(&self) -> Option<FfiZoom> {
        self.lock().zoom().map(Into::into)
    }

    /// the adaptive contrast filter, as the file spells it
    pub fn background_filter(&self) -> Option<String> {
        self.lock()
            .background_filter()
            .map(|filter| filter.as_str().to_owned())
    }

    /// the transform matrix, as JSON
    pub fn transform(&self) -> Option<String> {
        self.lock().transform().map(json)
    }

    /// the record of keyboard use, as JSON
    pub fn keyboard_metadata(&self) -> Option<String> {
        self.lock().keyboard_metadata().map(json)
    }

    /// the `cPages` page list, as JSON
    pub fn page_list(&self) -> Option<String> {
        self.lock().page_list().map(json)
    }

    /// whether it is an EPUB the tablet never laid out, which lists no page ids, for a document
    /// whose bodies are `bodies`
    pub fn needs_page_ids(&self, bodies: &[FfiBodyKind]) -> bool {
        let bodies: Vec<rmapi::BodyKind> = bodies.iter().copied().map(Into::into).collect();
        self.lock().needs_page_ids(&bodies)
    }

    /// the pages that are not deleted, in order
    pub fn page_order(&self) -> Vec<PageId> {
        self.lock().page_order().collect()
    }

    /// set a field
    pub fn set_field(&self, field: FfiContentField) -> bool {
        self.edit()
            .map(|mut file| set_field(&mut file, &field))
            .is_some()
    }

    /// set the underlying file type
    pub fn set_file_type(&self, kind: FfiDocumentKind) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_file_type(kind.into());
            })
            .is_some()
    }

    /// set the title, authors, publisher and publication date, from JSON
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `book_info` is not such an object.
    pub fn set_book_info(&self, book_info: String) -> Result<bool, FfiParseError> {
        let book_info = from_json(&book_info)?;
        Ok(self
            .edit()
            .map(|mut file| {
                file.set_book_info(book_info);
            })
            .is_some())
    }

    /// set the extra metadata, from a JSON object
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `extra_metadata` is not a JSON object.
    pub fn set_extra_metadata(&self, extra_metadata: String) -> Result<bool, FfiParseError> {
        let extra_metadata = from_json(&extra_metadata)?;
        Ok(self
            .edit()
            .map(|mut file| {
                file.set_extra_metadata(extra_metadata);
            })
            .is_some())
    }

    /// set the tags, stamps and all, from JSON
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `tags` is not a list of tags.
    pub fn set_tags(&self, tags: Option<String>) -> Result<bool, FfiParseError> {
        let tags = tags.map(|text| from_json(&text)).transpose()?;
        Ok(self
            .edit()
            .map(|mut file| {
                file.set_tags(tags);
            })
            .is_some())
    }

    /// set the page tags, stamps and all, from JSON
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `page_tags` is not a list of page tags.
    pub fn set_page_tags(&self, page_tags: Option<String>) -> Result<bool, FfiParseError> {
        let page_tags = page_tags.map(|text| from_json(&text)).transpose()?;
        Ok(self
            .edit()
            .map(|mut file| {
                file.set_page_tags(page_tags);
            })
            .is_some())
    }

    /// set the format version
    pub fn set_format_version(&self, version: Option<i64>) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_format_version(version);
            })
            .is_some()
    }

    /// set the page the document was last left on, counting from zero
    pub fn set_last_opened_page(&self, page: Option<u32>) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_last_opened_page(page);
            })
            .is_some()
    }

    /// set `pageCount` alone
    pub fn set_raw_page_count(&self, count: i64) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_raw_page_count(count);
            })
            .is_some()
    }

    /// set `originalPageCount`
    pub fn set_original_page_count(&self, count: Option<i64>) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_original_page_count(count);
            })
            .is_some()
    }

    /// set the `pages` list alone, or remove it for `None`
    pub fn set_raw_pages(&self, pages: Option<Vec<PageId>>) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_raw_pages(pages.map(rmapi::files::Nullable::Value));
            })
            .is_some()
    }

    /// set the `pages` list to null
    pub fn set_raw_pages_null(&self) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_raw_pages(Some(rmapi::files::Nullable::Null));
            })
            .is_some()
    }

    /// set `redirectionPageMap` alone
    pub fn set_redirection_page_map(&self, map: Option<Vec<i64>>) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_redirection_page_map(map);
            })
            .is_some()
    }

    /// set the size of the files, as the file has it
    pub fn set_size_in_bytes(&self, size: Option<String>) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_size_in_bytes(size.as_deref());
            })
            .is_some()
    }

    /// set the `dummyDocument` flag
    pub fn set_dummy_document(&self, dummy: Option<bool>) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_dummy_document(dummy);
            })
            .is_some()
    }

    /// set the transform matrix, from JSON
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `transform` is not such an object.
    pub fn set_transform(&self, transform: Option<String>) -> Result<bool, FfiParseError> {
        let transform = transform.map(|text| from_json(&text)).transpose()?;
        Ok(self
            .edit()
            .map(|mut file| {
                file.set_transform(transform);
            })
            .is_some())
    }

    /// set the record of keyboard use, from JSON
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `keyboard` is not such an object.
    pub fn set_keyboard_metadata(&self, keyboard: Option<String>) -> Result<bool, FfiParseError> {
        let keyboard = keyboard.map(|text| from_json(&text)).transpose()?;
        Ok(self
            .edit()
            .map(|mut file| {
                file.set_keyboard_metadata(keyboard);
            })
            .is_some())
    }

    /// set the whole `cPages` page list, from JSON
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `page_list` is not a page list.
    pub fn set_page_list(&self, page_list: Option<String>) -> Result<bool, FfiParseError> {
        let page_list = page_list.map(|text| from_json(&text)).transpose()?;
        Ok(self
            .edit()
            .map(|mut file| {
                file.set_page_list(page_list);
            })
            .is_some())
    }

    /// set the page ids of a document without `cPages`, with `redirectionPageMap` `0..n` and
    /// both page counts `n`
    ///
    /// # Errors
    /// `FfiContentEditError::HasPageList` if the document has `cPages`, and `DuplicatePage` if
    /// `pages` lists an id twice.
    pub fn set_pages(&self, pages: Vec<PageId>) -> Result<bool, FfiContentEditError> {
        let Some(mut file) = self.edit() else {
            return Ok(false);
        };
        file.set_pages(&pages)?;
        Ok(true)
    }

    /// add the tag `name`, unless the document has it
    pub fn add_tag(&self, name: String) -> bool {
        self.edit()
            .map(|mut file| {
                file.add_tag(&name);
            })
            .is_some()
    }

    /// remove the tag `name`
    pub fn remove_tag(&self, name: String) -> bool {
        self.edit()
            .map(|mut file| {
                file.remove_tag(&name);
            })
            .is_some()
    }

    /// add the tag `name` to page `page`
    ///
    /// # Errors
    /// `FfiContentEditError::PageNotFound` if the document lists no such page.
    pub fn add_page_tag(&self, page: PageId, name: String) -> Result<bool, FfiContentEditError> {
        let Some(mut file) = self.edit() else {
            return Ok(false);
        };
        file.add_page_tag(page, &name)?;
        Ok(true)
    }

    /// remove the tag `name` from page `page`
    ///
    /// # Errors
    /// `FfiContentEditError::PageNotFound` if the document lists no such page.
    pub fn remove_page_tag(&self, page: PageId, name: String) -> Result<bool, FfiContentEditError> {
        let Some(mut file) = self.edit() else {
            return Ok(false);
        };
        file.remove_page_tag(page, &name)?;
        Ok(true)
    }

    /// add a blank page at `position`, returning its id
    ///
    /// # Errors
    /// `FfiContentEditError` if the page list cannot be edited.
    pub fn add_page(
        &self,
        position: FfiPagePosition,
    ) -> Result<Option<PageId>, FfiContentEditError> {
        let Some(mut file) = self.edit() else {
            return Ok(None);
        };
        Ok(Some(file.add_page(position.into())?))
    }

    /// add a blank page right after `after`, returning its id
    ///
    /// # Errors
    /// `FfiContentEditError` if there is no such page or the page list cannot be edited.
    pub fn add_page_after(&self, after: PageId) -> Result<Option<PageId>, FfiContentEditError> {
        let Some(mut file) = self.edit() else {
            return Ok(None);
        };
        Ok(Some(file.add_page_after(after)?))
    }

    /// move `page` to `position`
    ///
    /// # Errors
    /// `FfiContentEditError` if there is no such page or the page list cannot be edited.
    pub fn move_page(
        &self,
        page: PageId,
        position: FfiPagePosition,
    ) -> Result<bool, FfiContentEditError> {
        let Some(mut file) = self.edit() else {
            return Ok(false);
        };
        file.move_page(page, position.into())?;
        Ok(true)
    }

    /// move `page` right after `after`
    ///
    /// # Errors
    /// `FfiContentEditError` if there is no such page or the page list cannot be edited.
    pub fn move_page_after(
        &self,
        page: PageId,
        after: PageId,
    ) -> Result<bool, FfiContentEditError> {
        let Some(mut file) = self.edit() else {
            return Ok(false);
        };
        file.move_page_after(page, after)?;
        Ok(true)
    }

    /// delete `page`
    ///
    /// # Errors
    /// `FfiContentEditError` if there is no such page or the page list cannot be edited.
    pub fn delete_page(&self, page: PageId) -> Result<bool, FfiContentEditError> {
        let Some(mut file) = self.edit() else {
            return Ok(false);
        };
        file.delete_page(page)?;
        Ok(true)
    }
}

#[uniffi::export]
impl FfiFolderContent {
    /// read a folder's `.content`, as of `read_at` in epoch milliseconds, or now
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `bytes` are not one.
    #[uniffi::constructor]
    pub fn parse(bytes: Bytes, read_at: Option<u64>) -> Result<Arc<Self>, FfiParseError> {
        FolderContent::parse(&bytes.0, read_time(read_at))
            .map(Self::wrap)
            .map_err(|error| parse_failure(&error))
    }

    /// the tags, as JSON
    pub fn tags(&self) -> Option<String> {
        self.lock().tags().map(json)
    }

    /// set the tags, stamps and all, from JSON
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `tags` is not a list of tags.
    pub fn set_tags(&self, tags: Option<String>) -> Result<bool, FfiParseError> {
        let tags = tags.map(|text| from_json(&text)).transpose()?;
        Ok(self
            .edit()
            .map(|mut file| {
                file.set_tags(tags);
            })
            .is_some())
    }

    /// add the tag `name`, unless the folder has it
    pub fn add_tag(&self, name: String) -> bool {
        self.edit()
            .map(|mut file| {
                file.add_tag(&name);
            })
            .is_some()
    }

    /// remove the tag `name`
    pub fn remove_tag(&self, name: String) -> bool {
        self.edit()
            .map(|mut file| {
                file.remove_tag(&name);
            })
            .is_some()
    }
}

#[uniffi::export]
impl FfiTemplateContent {
    /// read a template's `.content`, as of `read_at` in epoch milliseconds, or now
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `bytes` are not one.
    #[uniffi::constructor]
    pub fn parse(bytes: Bytes, read_at: Option<u64>) -> Result<Arc<Self>, FfiParseError> {
        TemplateContent::parse(&bytes.0, read_time(read_at))
            .map(Self::wrap)
            .map_err(|error| parse_failure(&error))
    }
}

#[uniffi::export]
impl FfiTemplate {
    /// a new template's definition, made now
    #[uniffi::constructor]
    #[must_use]
    pub fn create(name: String, orientation: String) -> Arc<Self> {
        Self::wrap(Template::new(name, spelled(orientation)))
    }

    /// read a `.template`, as of `read_at` in epoch milliseconds, or now
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `bytes` are not one.
    #[uniffi::constructor]
    pub fn parse(bytes: Bytes, read_at: Option<u64>) -> Result<Arc<Self>, FfiParseError> {
        Template::parse(&bytes.0, read_time(read_at))
            .map(Self::wrap)
            .map_err(|error| parse_failure(&error))
    }

    /// the name shown for the template
    pub fn name(&self) -> String {
        self.lock().name().to_owned()
    }

    /// the author
    pub fn author(&self) -> String {
        self.lock().author().to_owned()
    }

    /// the icon, as the file has it
    pub fn icon_data(&self) -> String {
        self.lock().icon_data().to_owned()
    }

    /// the categories it is listed under
    pub fn categories(&self) -> Vec<String> {
        self.lock().categories().to_vec()
    }

    /// the labels
    pub fn labels(&self) -> Option<Vec<String>> {
        self.lock().labels().map(<[String]>::to_vec)
    }

    /// how it is laid out, as the file spells it
    pub fn orientation(&self) -> String {
        self.lock().orientation().as_str().to_owned()
    }

    /// the template's own version
    pub fn template_version(&self) -> String {
        self.lock().template_version().to_owned()
    }

    /// the screens it supports, as the file spells them
    pub fn supported_screens(&self) -> Option<Vec<String>> {
        self.lock().supported_screens().map(|screens| {
            screens
                .iter()
                .map(|screen| screen.as_str().to_owned())
                .collect()
        })
    }

    /// what it draws, as a JSON array
    pub fn items(&self) -> String {
        json(self.lock().items())
    }

    /// the constants its items use, as a JSON array
    pub fn constants(&self) -> Option<String> {
        self.lock().constants().map(json)
    }

    /// the format version
    pub fn format_version(&self) -> Option<i64> {
        self.lock().format_version()
    }

    /// rename it
    pub fn set_name(&self, name: String) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_name(name);
            })
            .is_some()
    }

    /// set the author
    pub fn set_author(&self, author: String) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_author(author);
            })
            .is_some()
    }

    /// set the icon
    pub fn set_icon_data(&self, icon: String) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_icon_data(icon);
            })
            .is_some()
    }

    /// set how it is laid out, as the file spells it
    pub fn set_orientation(&self, orientation: String) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_orientation(spelled(orientation));
            })
            .is_some()
    }

    /// set the template's own version
    pub fn set_template_version(&self, version: String) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_template_version(version);
            })
            .is_some()
    }

    /// set the categories
    pub fn set_categories(&self, categories: Vec<String>) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_categories(categories);
            })
            .is_some()
    }

    /// set the labels
    pub fn set_labels(&self, labels: Option<Vec<String>>) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_labels(labels);
            })
            .is_some()
    }

    /// set the screens it supports, as the file spells them
    pub fn set_supported_screens(&self, screens: Option<Vec<String>>) -> bool {
        let screens = screens.map(|screens| screens.into_iter().map(spelled).collect());
        self.edit()
            .map(|mut file| {
                file.set_supported_screens(screens);
            })
            .is_some()
    }

    /// set what it draws, from a JSON array
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `items` is not a JSON array.
    pub fn set_items(&self, items: String) -> Result<bool, FfiParseError> {
        let items = from_json(&items)?;
        Ok(self
            .edit()
            .map(|mut file| {
                file.set_items(items);
            })
            .is_some())
    }

    /// set the format version
    pub fn set_format_version(&self, version: Option<i64>) -> bool {
        self.edit()
            .map(|mut file| {
                file.set_format_version(version);
            })
            .is_some()
    }

    /// set the constants, from a JSON array of objects
    ///
    /// # Errors
    /// `FfiParseError::Invalid` if `constants` is not a JSON array of objects.
    pub fn set_constants(&self, constants: Option<String>) -> Result<bool, FfiParseError> {
        let constants = constants.map(|text| from_json(&text)).transpose()?;
        Ok(self
            .edit()
            .map(|mut file| {
                file.set_constants(constants);
            })
            .is_some())
    }
}

/// any item's `.content`
#[derive(Debug, uniffi::Enum)]
pub enum FfiContent {
    /// a document's
    Document {
        /// the content
        content: Arc<FfiDocumentContent>,
    },
    /// a folder's
    Folder {
        /// the content
        content: Arc<FfiFolderContent>,
    },
    /// a template's
    Template {
        /// the content
        content: Arc<FfiTemplateContent>,
    },
}

impl From<rmapi::files::Content> for FfiContent {
    fn from(content: rmapi::files::Content) -> Self {
        match content {
            rmapi::files::Content::Folder(content) => Self::Folder {
                content: FfiFolderContent::wrap(content),
            },
            rmapi::files::Content::Template(content) => Self::Template {
                content: FfiTemplateContent::wrap(content),
            },
            rmapi::files::Content::Document(content) => Self::Document {
                content: FfiDocumentContent::wrap(content),
            },
            #[expect(
                clippy::unreachable,
                reason = "the core reads contents of the three kinds only"
            )]
            other => unreachable!("a content of a kind the core added: {other:?}"),
        }
    }
}

impl FfiContent {
    /// the core's value, out for a put until the guard drops, or `None` while a run has it
    pub(crate) fn take(&self) -> Option<TakenContent<'_>> {
        Some(match self {
            Self::Document { content } => TakenContent::Document(Box::new(content.take()?)),
            Self::Folder { content } => TakenContent::Folder(content.take()?),
            Self::Template { content } => TakenContent::Template(content.take()?),
        })
    }
}

/// a `.content` out for a put
pub(crate) enum TakenContent<'content> {
    /// a document's
    Document(Box<Taken<&'content FfiDocumentContent>>),
    /// a folder's
    Folder(Taken<&'content FfiFolderContent>),
    /// a template's
    Template(Taken<&'content FfiTemplateContent>),
}

impl TakenContent<'_> {
    /// a copy of the file
    pub(crate) fn copy(&self) -> Option<rmapi::files::Content> {
        Some(match self {
            Self::Document(taken) => rmapi::files::Content::Document(taken.file()?.clone()),
            Self::Folder(taken) => rmapi::files::Content::Folder(taken.file()?.clone()),
            Self::Template(taken) => rmapi::files::Content::Template(taken.file()?.clone()),
        })
    }

    /// take `content`, of the same kind, as the file
    pub(crate) fn replace(&mut self, content: rmapi::files::Content) {
        match (self, content) {
            (Self::Document(taken), rmapi::files::Content::Document(content)) => {
                if let Some(file) = taken.file_mut() {
                    *file = content;
                }
            }
            (Self::Folder(taken), rmapi::files::Content::Folder(content)) => {
                if let Some(file) = taken.file_mut() {
                    *file = content;
                }
            }
            (Self::Template(taken), rmapi::files::Content::Template(content)) => {
                if let Some(file) = taken.file_mut() {
                    *file = content;
                }
            }
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::{DocumentContent, Metadata, PageHighlights, PageIdSeed, PageMetadata, Template};
    use std::path::PathBuf;

    /// the bytes the core writes for the file `name` under `testdata/files`, read and written
    /// back unedited
    fn written(name: &str, bytes: &[u8]) -> Vec<u8> {
        match name {
            "metadata.json" => Metadata::parse(bytes).expect("a metadata").to_bytes(),
            "content.json" => DocumentContent::parse(bytes, 0, PageIdSeed::random())
                .expect("a content")
                .to_bytes(),
            "template.json" => Template::parse(bytes, 0).expect("a template").to_bytes(),
            "highlights.json" => PageHighlights::parse(bytes).expect("highlights").to_bytes(),
            "pagemetadata.json" => PageMetadata::parse(bytes)
                .expect("page metadata")
                .to_bytes(),
            other => panic!("no reader for {other}"),
        }
    }

    /// each file under `testdata/files` written back as the core writes it, which the Kotlin
    /// module's files must match byte for byte; `RMAPI_WRITE_FIXTURES=1` rewrites them
    #[test]
    fn the_shared_file_fixtures_are_what_the_core_writes() {
        let directory = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../testdata/files");
        let rewrite = std::env::var_os("RMAPI_WRITE_FIXTURES").is_some();
        for name in [
            "metadata.json",
            "content.json",
            "template.json",
            "highlights.json",
            "pagemetadata.json",
        ] {
            let read = std::fs::read(directory.join(name)).expect("the fixture exists");
            let expected = written(name, &read);
            let golden = directory.join(name.replace(".json", ".written.json"));
            if rewrite {
                std::fs::write(&golden, &expected).expect("the golden is written");
            }
            let stored = std::fs::read(&golden).expect("the golden exists");
            assert_eq!(
                String::from_utf8_lossy(&stored),
                String::from_utf8_lossy(&expected),
                "{name}"
            );
        }
    }
}
