//! a page held across the boundary: read on its own, fetched by a client, or opened in a
//! library
//!
//! Every page the host holds is one `FfiPage`, whatever holds it in the core, so the calls that
//! read and edit a page are exported once. A read takes the page as the core's `Page`, which
//! each holder derefs to, and an edit takes it as a `PageMut`, which each holder gives as its
//! own install: a page on its own as the install the host names, a client's page as the
//! client, and a library's open page as the library.

use std::fmt::{self, Formatter};
use std::ops::Deref;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use rmapi::files::Orientation;
use rmapi::files::page::{
    At, Bounds, Color, DeviceModel, DrawnId, EditError, Highlight, InlineFormat, InstallId,
    LayerError, LayerId, LayerMut, MergeError, MergeSide, Over, Page, PageGeometry, PageMut,
    PageVersion, ParagraphStyle, PointBytes, ReadError, Rectangle, Slot, TextEntry, TextError,
    TextFormat, TextMut, TextOffset, TextWidth, Transform,
};
use rmapi::library::OpenPage;
use rmapi::{ClientPage, TypedRef};

use crate::blocks::{FfiBlocksPage, FfiLegacyPage};
use crate::bytes::Bytes;
use crate::client::CoreLibrary;
use crate::conflict::{FfiAuthorError, FfiCrdtId, FfiMergePart, FfiResolveError, FfiSequence};
use crate::error::family;
use crate::files::FfiDeviceModel;
use crate::held::{FfiHeldRun, Shared};
use crate::ids::FfiRef;
use crate::views::PageChanges;

uniffi::custom_type!(LayerId, Vec<u8>, {
    remote,
    lower: |id| id.to_raw().to_vec(),
    try_lift: |bytes| Ok(LayerId::from_raw(<[u8; 25]>::try_from(bytes.as_slice())?)),
});

uniffi::custom_type!(DrawnId, Vec<u8>, {
    remote,
    lower: |id| id.to_raw().to_vec(),
    try_lift: |bytes| Ok(DrawnId::from_raw(<[u8; 25]>::try_from(bytes.as_slice())?)),
});

/// what holds a page in the core
pub(crate) enum PageHolder {
    /// a page on its own, which no client or library knows of
    Plain(Page),
    /// a page a client fetched, claimed until it is released
    Client(Box<ClientPage<Shared>>),
    /// a client's page out for a push or pull: a copy to read meanwhile, and the document's
    /// reference
    Pushing(Page, FfiRef),
    /// a page opened in a library, merged into it when it is closed
    Open(OpenPage<Arc<CoreLibrary>>),
    /// nothing: the page was released or closed
    Released,
}

/// what an into-inner of a client's page found
#[derive(Debug, uniffi::Enum)]
pub enum FfiHeldPage {
    /// the page let go from its client
    Ran {
        /// the document's reference
        item: FfiRef,
        /// the page on its own
        page: Arc<FfiPage>,
    },
    /// a push or pull of the page is running
    Running,
    /// no client holds the page
    NotHeld,
}

/// a page the host holds
#[derive(uniffi::Object)]
pub struct FfiPage(Mutex<PageHolder>);

impl fmt::Debug for FfiPage {
    fn fmt(&self, formatter: &mut Formatter<'_>) -> fmt::Result {
        formatter.write_str("FfiPage")
    }
}

impl FfiPage {
    /// hold `holder`
    pub(crate) fn holding(holder: PageHolder) -> Arc<Self> {
        Arc::new(Self(Mutex::new(holder)))
    }

    /// what holds the page, to read or edit
    pub(crate) fn lock(&self) -> MutexGuard<'_, PageHolder> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// what held the page, leaving it released
    pub(crate) fn take(&self) -> PageHolder {
        std::mem::replace(&mut *self.lock(), PageHolder::Released)
    }

    /// run `read` on the page
    pub(crate) fn read<T>(&self, read: impl FnOnce(&Page) -> T) -> Result<T, FfiPageEditError> {
        match &*self.lock() {
            PageHolder::Plain(page) | PageHolder::Pushing(page, _) => Ok(read(page)),
            PageHolder::Client(page) => Ok(read(page)),
            PageHolder::Open(page) => Ok(read(page)),
            PageHolder::Released => Err(released()),
        }
    }

    /// the client's page, out for a push or pull until the guard drops, or `None` if this is
    /// not a client's page or a run has it
    fn take_client(&self) -> Option<TakenPage<&Self>> {
        take_page(self)
    }

    /// why a push or pull could not take the page: a run has it, or no client holds it
    pub(crate) fn refusal(&self) -> FfiHeldRun {
        if matches!(&*self.lock(), PageHolder::Pushing(..)) {
            FfiHeldRun::Running
        } else {
            FfiHeldRun::NotHeld
        }
    }

    /// a copy of the page, which keeps none of its slots
    pub(crate) fn copy(&self) -> Result<Page, FfiPageEditError> {
        self.read(Page::clone)
    }

    /// run `edit` on the page as its holder's install, or as `install` for a page on its own
    fn edit<T>(
        &self,
        install: Option<InstallId>,
        edit: impl FnOnce(&mut PageMut<'_>) -> Result<T, FfiPageEditError>,
    ) -> Result<T, FfiPageEditError> {
        match &mut *self.lock() {
            PageHolder::Plain(page) => {
                let install = install.ok_or_else(|| FfiPageEditError::NoInstall {
                    description: "a page on its own is edited as an install id".to_owned(),
                })?;
                edit(&mut page.edit_as(install)?)
            }
            PageHolder::Client(_) | PageHolder::Open(_) if install.is_some() => {
                Err(FfiPageEditError::NoInstall {
                    description: "a held page is edited as its holder, not as an install id"
                        .to_owned(),
                })
            }
            PageHolder::Client(page) => edit(&mut page.edit()?),
            PageHolder::Open(page) => edit(&mut *page.edit()?),
            PageHolder::Pushing(..) => Err(FfiPageEditError::Other {
                description: "a push or pull of the page is running".to_owned(),
            }),
            PageHolder::Released => Err(released()),
        }
    }

    /// run `edit` on one layer of the page
    fn edit_layer<T>(
        &self,
        install: Option<InstallId>,
        layer: LayerId,
        edit: impl FnOnce(&mut LayerMut<'_>) -> Result<T, LayerError>,
    ) -> Result<T, FfiPageEditError> {
        self.edit(install, |page| {
            let mut found = page.layer(layer).ok_or_else(|| FfiPageEditError::NoLayer {
                description: format!("the page has no layer {layer}"),
            })?;
            Ok(edit(&mut found)?)
        })
    }

    /// run `edit` on the page's typed text
    fn edit_text<T>(
        &self,
        install: Option<InstallId>,
        edit: impl FnOnce(&mut TextMut<'_>) -> Result<T, TextError>,
    ) -> Result<T, FfiPageEditError> {
        self.edit(install, |page| match page.text() {
            TextEntry::Occupied(mut text) => Ok(edit(&mut text)?),
            TextEntry::Vacant(_) => Err(FfiPageEditError::NoText {
                description: "the page has no typed text".to_owned(),
            }),
        })
    }
}

/// the document reference of a client's page, as the host holds it
fn document_ref(page: &ClientPage<Shared>) -> FfiRef {
    FfiRef::typed(TypedRef::Document(page.item()))
}

/// the client's page `holder` holds, out for a push or pull until the guard drops, or `None`
/// if it is not a client's page or a run has it
///
/// `holder` is a reference for a run of one call, or an `Arc` for a run on another thread.
pub(crate) fn take_page<P: Deref<Target = FfiPage>>(holder: P) -> Option<TakenPage<P>> {
    let mut slot = holder.lock();
    let PageHolder::Client(page) = &*slot else {
        return None;
    };
    let pushing = PageHolder::Pushing(Page::clone(page), document_ref(page));
    let page = match std::mem::replace(&mut *slot, pushing) {
        PageHolder::Client(page) => page,
        other => {
            *slot = other;
            return None;
        }
    };
    drop(slot);
    Some(TakenPage {
        holder,
        page: Some(page),
    })
}

/// a client's page out for a push or pull, put back when this drops
pub(crate) struct TakenPage<P: Deref<Target = FfiPage>> {
    /// where it goes back to
    holder: P,
    /// the page, until it goes back
    page: Option<Box<ClientPage<Shared>>>,
}

impl<P: Deref<Target = FfiPage>> TakenPage<P> {
    /// the page
    pub(crate) fn page(&mut self) -> Option<&mut ClientPage<Shared>> {
        self.page.as_deref_mut()
    }
}

impl<P: Deref<Target = FfiPage>> Drop for TakenPage<P> {
    fn drop(&mut self) {
        let mut holder = self.holder.lock();
        // a page released while out lets its claim go here, with the page
        if let (Some(page), PageHolder::Pushing(..)) = (self.page.take(), &*holder) {
            *holder = PageHolder::Client(page);
        }
    }
}

/// the failure of a call on a page already released or closed
fn released() -> FfiPageEditError {
    FfiPageEditError::Released {
        description: "the page was released".to_owned(),
    }
}

family! {
    /// why bytes could not be read as a `.rm` page, the core's `ReadError`
    FfiReadError {
        /// shorter than a header, or a version 3 or 5 page that ends inside a stroke
        TooShort {},
        /// the header is not a `.rm` header
        NotRm { header: Vec<u8> },
        /// the header is not a version 6 header
        NotVersion6 {},
        /// more blocks than a page may hold
        TooManyBlocks {},
        /// a version this core does not read
        UnsupportedVersion { version: String },
        /// a version 3 or 5 page counts more than its bytes hold
        CountTooLarge { count: u32, remaining: u64 },
        /// a failure a newer core added
        Other {},
    }
}

impl From<ReadError> for FfiReadError {
    fn from(error: ReadError) -> Self {
        let description = error.to_string();
        match error {
            ReadError::TooShort => Self::TooShort { description },
            ReadError::NotRm { header } => Self::NotRm {
                header: header.to_vec(),
                description,
            },
            ReadError::NotVersion6 => Self::NotVersion6 { description },
            ReadError::TooManyBlocks => Self::TooManyBlocks { description },
            ReadError::UnsupportedVersion { version } => Self::UnsupportedVersion {
                version: version.to_string(),
                description,
            },
            ReadError::CountTooLarge { count, remaining } => Self::CountTooLarge {
                count,
                remaining: remaining as u64,
                description,
            },
            _ => Self::Other { description },
        }
    }
}

/// a side of a merge
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiMergeSide {
    /// the page merged into
    Ours,
    /// the page merged in
    Theirs,
}

impl From<MergeSide> for FfiMergeSide {
    fn from(side: MergeSide) -> Self {
        match side {
            MergeSide::Theirs => Self::Theirs,
            MergeSide::Ours => Self::Ours,
        }
    }
}

family! {
    /// why two pages could not be merged, the core's `MergeError`
    FfiMergeError {
        /// a side is not a version 6 page
        Unreadable { side: FfiMergeSide, error: FfiReadError },
        /// a side holds something the merge cannot write back
        Unrepresentable { side: FfiMergeSide },
        /// the author tables cannot be combined
        Authors { error: FfiAuthorError },
        /// one id has a different live value on each side
        Values { sequence: FfiSequence, item: FfiCrdtId },
        /// one id was inserted between different neighbors on each side
        Neighbors { sequence: FfiSequence, item: FfiCrdtId },
        /// a part that must be the same differs
        Differs { part: FfiMergePart },
        /// the merged page does not resolve
        Unresolved { error: FfiResolveError },
        /// a failure a newer core added
        Other {},
    }
}

impl From<MergeError> for FfiMergeError {
    fn from(error: MergeError) -> Self {
        let description = error.to_string();
        match error {
            MergeError::Unreadable { side, error } => Self::Unreadable {
                side: side.into(),
                error: error.into(),
                description,
            },
            MergeError::Unrepresentable(side) => Self::Unrepresentable {
                side: side.into(),
                description,
            },
            MergeError::Authors(error) => Self::Authors {
                error: (&error).into(),
                description,
            },
            MergeError::Values { sequence, item } => Self::Values {
                sequence: sequence.into(),
                item: item.into(),
                description,
            },
            MergeError::Neighbors { sequence, item } => Self::Neighbors {
                sequence: sequence.into(),
                item: item.into(),
                description,
            },
            MergeError::Differs(part) => match FfiMergePart::of(part) {
                Some(part) => Self::Differs { part, description },
                None => Self::Other { description },
            },
            MergeError::Unresolved(error) => Self::Unresolved {
                error: (&error).into(),
                description,
            },
            _ => Self::Other { description },
        }
    }
}

family! {
    /// why a read or an edit of a page failed: the core's `EditError`, `LayerError` and
    /// `TextError`, each variant named for its family, and the host's own misuses
    FfiPageEditError {
        /// `EditError::ReadOnly`
        EditReadOnly {},
        /// `EditError::Authors`
        EditAuthors { error: FfiAuthorError },
        /// `EditError::TooLarge`
        EditTooLarge {},
        /// `LayerError::CountersUsedUp`
        LayerCountersUsedUp {},
        /// `LayerError::TooLarge`
        LayerTooLarge {},
        /// `LayerError::SlotNotFound`
        LayerSlotNotFound { slot: u64 },
        /// `LayerError::Damaged`
        LayerDamaged { error: Option<FfiResolveError> },
        /// `TextError::CountersUsedUp`
        TextCountersUsedUp {},
        /// `TextError::TooLarge`
        TextTooLarge {},
        /// `TextError::BadTextRange`
        TextBadTextRange { start: u64, end: u64, end_of_text: u64 },
        /// `TextError::NotOnCharBoundary`
        TextNotOnCharBoundary { offset: u64 },
        /// `TextError::Damaged`
        TextDamaged { error: Option<FfiResolveError> },
        /// the page has no layer of that id
        NoLayer {},
        /// the page has no typed text
        NoText {},
        /// a page on its own was edited with no install id, or a held page with one
        NoInstall {},
        /// the page was released or closed
        Released {},
        /// strokes in a buffer that is not one
        BadStrokes {},
        /// a failure a newer core added
        Other {},
    }
}

impl From<EditError> for FfiPageEditError {
    fn from(error: EditError) -> Self {
        let description = error.to_string();
        match error {
            EditError::ReadOnly => Self::EditReadOnly { description },
            EditError::Authors(error) => Self::EditAuthors {
                error: (&error).into(),
                description,
            },
            EditError::TooLarge => Self::EditTooLarge { description },
            _ => Self::Other { description },
        }
    }
}

impl From<LayerError> for FfiPageEditError {
    fn from(error: LayerError) -> Self {
        let description = error.to_string();
        match error {
            LayerError::CountersUsedUp => Self::LayerCountersUsedUp { description },
            LayerError::TooLarge => Self::LayerTooLarge { description },
            LayerError::SlotNotFound(slot) => Self::LayerSlotNotFound {
                slot: slot.to_raw(),
                description,
            },
            LayerError::Damaged(error) => Self::LayerDamaged {
                error: error.as_ref().map(Into::into),
                description,
            },
            _ => Self::Other { description },
        }
    }
}

impl From<TextError> for FfiPageEditError {
    fn from(error: TextError) -> Self {
        let description = error.to_string();
        match error {
            TextError::CountersUsedUp => Self::TextCountersUsedUp { description },
            TextError::TooLarge => Self::TextTooLarge { description },
            TextError::BadTextRange {
                start,
                end,
                end_of_text,
            } => Self::TextBadTextRange {
                start: start.to_raw() as u64,
                end: end.to_raw() as u64,
                end_of_text: end_of_text.to_raw() as u64,
                description,
            },
            TextError::NotOnCharBoundary(offset) => Self::TextNotOnCharBoundary {
                offset: offset.to_raw() as u64,
                description,
            },
            TextError::Damaged(error) => Self::TextDamaged {
                error: error.as_ref().map(Into::into),
                description,
            },
            _ => Self::Other { description },
        }
    }
}

/// a page's version: the stamp of the page it is of and a number
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiPageVersion {
    /// the stamp of the page
    pub stamp: u32,
    /// the number within that page
    pub number: u64,
}

impl From<PageVersion> for FfiPageVersion {
    fn from(version: PageVersion) -> Self {
        let (stamp, number) = version.to_raw();
        Self { stamp, number }
    }
}

impl From<FfiPageVersion> for PageVersion {
    fn from(version: FfiPageVersion) -> Self {
        Self::from_raw((version.stamp, version.number))
    }
}

/// a layer of a page, with the slots of what it shows
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiLayer {
    /// its id
    pub id: LayerId,
    /// its name
    pub name: String,
    /// whether it is shown
    pub visible: bool,
    /// whether it is the page's selected layer
    pub current: bool,
    /// its strokes' slots, in drawing order
    pub strokes: Vec<u64>,
    /// its highlights' slots, in order
    pub highlights: Vec<u64>,
}

/// a page's layers, with everything the page shows as a buffer of kind 1 that holds their
/// strokes and highlights
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiPageSnapshot {
    /// the layers, in order
    pub layers: Vec<FfiLayer>,
    /// the whole page from nothing
    pub shown: PageChanges,
}

/// the smallest rectangle holding a stroke's points
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct FfiBounds {
    /// the least x
    pub min_x: f32,
    /// the least y
    pub min_y: f32,
    /// the greatest x
    pub max_x: f32,
    /// the greatest y
    pub max_y: f32,
}

/// a stroke of a page, its points as the page stores them
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiStroke {
    /// its slot
    pub slot: u64,
    /// its own id
    pub id: DrawnId,
    /// the pen code
    pub pen: u32,
    /// the color code
    pub color: u32,
    /// the color as `0xAARRGGBB`
    pub color_rgba: Option<u32>,
    /// the pen size it was drawn at
    pub thickness_scale: f64,
    /// how far along the stroke its first point lies
    pub starting_length: f32,
    /// 1 for points of 24 bytes, 2 for points of 14
    pub encoding: u8,
    /// the points
    pub points: Bytes,
    /// the smallest rectangle holding them
    pub bounds: Option<FfiBounds>,
}

/// a rectangle a highlight covers
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct FfiRectangle {
    /// the left edge
    pub x: f64,
    /// the top edge
    pub y: f64,
    /// the width
    pub width: f64,
    /// the height
    pub height: f64,
}

/// a highlight of underlying text
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiHighlight {
    /// the color code
    pub color: u32,
    /// the color as `0xAARRGGBB`
    pub color_rgba: Option<u32>,
    /// the highlighted text
    pub text: String,
    /// the offset into the underlying text
    pub start: Option<u32>,
    /// the length of the range
    pub length: Option<u32>,
    /// where it is drawn
    pub rectangles: Vec<FfiRectangle>,
}

impl From<&Highlight> for FfiHighlight {
    fn from(highlight: &Highlight) -> Self {
        Self {
            color: highlight.color.code(),
            color_rgba: highlight.color_rgba,
            text: highlight.text.clone(),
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
        }
    }
}

impl From<FfiHighlight> for Highlight {
    fn from(highlight: FfiHighlight) -> Self {
        let rectangles = highlight
            .rectangles
            .iter()
            .map(|rectangle| Rectangle {
                x: rectangle.x,
                y: rectangle.y,
                width: rectangle.width,
                height: rectangle.height,
            })
            .collect();
        let mut made = Self::new(highlight.color.into(), highlight.text, rectangles);
        made.color_rgba = highlight.color_rgba;
        made.start = highlight.start;
        made.length = highlight.length;
        made
    }
}

/// a highlight of a page, with its slot and id
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiDrawnHighlight {
    /// its slot
    pub slot: u64,
    /// its own id
    pub id: DrawnId,
    /// the highlight
    pub highlight: FfiHighlight,
}

/// an inline format code at an offset into typed text
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiFormatMark {
    /// the offset, in UTF-16 code units
    pub offset: u64,
    /// the code
    pub code: u32,
}

/// a paragraph of typed text: where it starts and its style code
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiParagraph {
    /// its start, in UTF-16 code units
    pub start: u64,
    /// its style code, if set
    pub style: Option<u8>,
}

/// a page's typed text
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiText {
    /// the characters, paragraphs separated by newlines
    pub text: String,
    /// the text box's left edge
    pub x: f64,
    /// its top edge
    pub y: f64,
    /// its width
    pub width: f32,
    /// the width setting's code, if the page records one
    pub width_setting: Option<u8>,
    /// the inline format codes, in order
    pub formats: Vec<FfiFormatMark>,
    /// the paragraphs, in order
    pub paragraphs: Vec<FfiParagraph>,
}

/// a page's size in device pixels
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiPaperSize {
    /// the width
    pub width: u32,
    /// the height
    pub height: u32,
}

/// a tablet's display
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiDeviceScreen {
    /// the model number, such as `RM110`
    pub model_number: String,
    /// the marketing name
    pub name: String,
    /// the portrait width in pixels
    pub width: u32,
    /// the portrait height in pixels
    pub height: u32,
    /// the density in dots per inch
    pub dpi: u32,
}

/// the display of tablet `model`
#[uniffi::export]
#[must_use]
pub fn device_screen(model: FfiDeviceModel) -> FfiDeviceScreen {
    let model = DeviceModel::from(model);
    let screen = model.screen();
    FfiDeviceScreen {
        model_number: model.model_number().to_owned(),
        name: screen.name.to_owned(),
        width: screen.width,
        height: screen.height,
        dpi: screen.dpi,
    }
}

/// the color to draw color code `code` in on a white page, as `0xRRGGBB`, black for an
/// unknown code
#[uniffi::export]
#[must_use]
pub const fn color_display_rgb(code: u32) -> u32 {
    Color::from_code(code).display_rgb()
}

/// the points of a stroke, six numbers each in `FfiStrokePoint`'s order, decoded from `bytes`
/// in the float encoding or the packed one, or none if `bytes` are not a whole number of points
#[uniffi::export]
#[must_use]
pub fn stroke_points(bytes: Bytes, float: bool) -> Option<Vec<f32>> {
    let points = if float {
        PointBytes::float(&bytes.0)
    } else {
        PointBytes::packed(&bytes.0)
    }?;
    Some(
        points
            .points()
            .flat_map(|point| {
                [
                    point.x,
                    point.y,
                    point.speed,
                    point.direction,
                    point.width,
                    point.pressure,
                ]
            })
            .collect(),
    )
}

/// what a page's strokes are drawn over
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Enum)]
pub enum FfiOver {
    /// a notebook page, the tablet's screen
    Notebook,
    /// a page of a PDF or EPUB document, `width` by `height` PDF points
    PdfPage {
        /// the width in PDF points
        width: f32,
        /// the height in PDF points
        height: f32,
    },
}

impl From<FfiOver> for Over {
    fn from(over: FfiOver) -> Self {
        match over {
            FfiOver::Notebook => Self::Notebook,
            FfiOver::PdfPage { width, height } => Self::PdfPage { width, height },
        }
    }
}

/// a page's size as a document shows it: the screen as the page stands, and how tall the page
/// has grown by being written further down
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct FfiPageSize {
    /// the screen's width
    pub width: f32,
    /// the screen's height
    pub height: f32,
    /// the page's height
    pub page_height: f32,
}

/// a place on a page as it is shown
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct FfiPoint {
    /// from the left edge
    pub x: f32,
    /// from the top edge
    pub y: f32,
}

/// a page's coordinates carried onto the page as it is shown
#[derive(Debug, Clone, Copy, uniffi::Object)]
pub struct FfiTransform(Transform);

#[uniffi::export]
impl FfiTransform {
    /// a stroke point's or a `.rm` highlight's place
    #[must_use]
    pub fn point(&self, x: f32, y: f32) -> FfiPoint {
        let (x, y) = self.0.point(x, y);
        FfiPoint { x, y }
    }

    /// a stroke's width, or any other length in the page's units
    #[must_use]
    pub fn width(&self, width: f32) -> f32 {
        self.0.width(width)
    }

    /// a highlight rectangle of the page's own file
    #[must_use]
    pub fn rectangle(&self, rectangle: FfiRectangle) -> FfiBounds {
        bounds(self.0.rectangle(&Rectangle {
            x: rectangle.x,
            y: rectangle.y,
            width: rectangle.width,
            height: rectangle.height,
        }))
    }

    /// a rectangle of a `.highlights` file
    #[must_use]
    pub fn highlight_rect(&self, rectangle: FfiRectangle) -> FfiBounds {
        bounds(self.0.highlight_rect(&Rectangle {
            x: rectangle.x,
            y: rectangle.y,
            width: rectangle.width,
            height: rectangle.height,
        }))
    }
}

/// what places a page's points on the page as it is shown
#[derive(Debug, Clone, Copy, uniffi::Object)]
pub struct FfiPageGeometry(PageGeometry);

#[uniffi::export]
impl FfiPageGeometry {
    /// the geometry of a page with no `.rm` file, as a blank page of `model` has it
    #[uniffi::constructor]
    #[must_use]
    pub fn blank(model: FfiDeviceModel) -> Arc<Self> {
        Arc::new(Self(PageGeometry::blank(model.into())))
    }

    /// the `.rm` format version the page is written in: 3, 5 or 6
    #[must_use]
    pub const fn format_version(&self) -> u8 {
        self.0.format_version()
    }

    /// the screen the page was drawn on, upright, in its pixels
    #[must_use]
    pub const fn screen(&self) -> FfiPaperSize {
        let (width, height) = self.0.screen();
        FfiPaperSize { width, height }
    }

    /// the page's size as a document standing `orientation`, as the file spells it, shows it
    #[must_use]
    pub fn size(&self, orientation: String) -> FfiPageSize {
        let size = self
            .0
            .size(&crate::files::spelled::<Orientation>(orientation));
        FfiPageSize {
            width: size.width(),
            height: size.height(),
            page_height: size.page_height(),
        }
    }

    /// how the page's coordinates land on the page shown standing `orientation`, as the file
    /// spells it, over `over`, or `None` over a document page whose size is not a finite
    /// number above 0
    #[must_use]
    pub fn frame(&self, orientation: String, over: FfiOver) -> Option<Arc<FfiTransform>> {
        let orientation = crate::files::spelled::<Orientation>(orientation);
        self.0
            .frame(&orientation, over.into())
            .map(|transform| Arc::new(FfiTransform(transform)))
    }
}

/// `bounds` as the host reads them
const fn bounds(bounds: Bounds) -> FfiBounds {
    FfiBounds {
        min_x: bounds.min_x,
        min_y: bounds.min_y,
        max_x: bounds.max_x,
        max_y: bounds.max_y,
    }
}

/// where a new item goes in a layer
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiAt {
    /// before every item
    Start,
    /// after every item
    End,
    /// after the item of a slot
    After {
        /// the slot
        slot: u64,
    },
}

impl From<FfiAt> for At {
    fn from(at: FfiAt) -> Self {
        match at {
            FfiAt::Start => Self::Start,
            FfiAt::End => Self::End,
            FfiAt::After { slot } => Self::After(Slot::from_raw(slot)),
        }
    }
}

/// a format a run of typed text is in
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiTextFormat {
    /// bold
    Bold,
    /// italic
    Italic,
}

/// an offset into typed text from the host's index
fn offset(units: u64) -> TextOffset {
    TextOffset::from_raw(usize::try_from(units).unwrap_or(usize::MAX))
}

/// the stroke `slot` names, as the host reads it
fn stroke_of(page: &Page, slot: u64) -> Option<FfiStroke> {
    let found = page.stroke(Slot::from_raw(slot))?;
    let stroke = found.stroke();
    Some(FfiStroke {
        slot,
        id: found.id(),
        pen: stroke.pen.code(),
        color: stroke.color.code(),
        color_rgba: stroke.color_rgba,
        thickness_scale: stroke.thickness_scale,
        starting_length: stroke.starting_length,
        encoding: match stroke.points.encoding() {
            rmapi::files::page::PointEncoding::Float => 1,
            _ => 2,
        },
        points: Bytes::of(stroke.points.as_bytes().to_vec()),
        bounds: found.bounds().map(|bounds| FfiBounds {
            min_x: bounds.min_x,
            min_y: bounds.min_y,
            max_x: bounds.max_x,
            max_y: bounds.max_y,
        }),
    })
}

#[uniffi::export]
impl FfiPage {
    /// read a `.rm` file
    ///
    /// # Errors
    /// `FfiReadError` if the bytes are not a page this core reads.
    #[uniffi::constructor]
    pub fn parse(bytes: Bytes) -> Result<Arc<Self>, FfiReadError> {
        Ok(Self::holding(PageHolder::Plain(Page::read(&bytes.0)?)))
    }

    /// a new page as tablet `model` makes it
    #[uniffi::constructor]
    #[must_use]
    pub fn blank(model: FfiDeviceModel) -> Arc<Self> {
        Self::holding(PageHolder::Plain(Page::blank(model.into())))
    }

    /// put this page's edits on `other`, a copy of the same page such as a newer one, and hold
    /// that, as the core's `Page::merge` does, keeping `other`'s authors in their places
    ///
    /// # Errors
    /// `FfiMergeError` if they cannot be merged without guessing, the page then left as it
    /// was, or `Other` for a page open in a library, while a push or pull of it runs, or if
    /// either was released.
    pub fn merge(&self, other: Arc<Self>) -> Result<(), FfiMergeError> {
        let theirs = other.copy().map_err(|error| FfiMergeError::Other {
            description: error.to_string(),
        })?;
        match &mut *self.lock() {
            PageHolder::Plain(page) => Ok(page.merge(&theirs)?),
            PageHolder::Client(page) => Ok(page.merge(&theirs)?),
            PageHolder::Open(_) => Err(FfiMergeError::Other {
                description: "a page open in a library is merged when it is closed".to_owned(),
            }),
            PageHolder::Pushing(..) => Err(FfiMergeError::Other {
                description: "a push or pull of the page is running".to_owned(),
            }),
            PageHolder::Released => Err(FfiMergeError::Other {
                description: released().to_string(),
            }),
        }
    }

    /// the page's version
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn version(&self) -> Result<FfiPageVersion, FfiPageEditError> {
        self.read(|page| page.version().into())
    }

    /// what the page shows differently since `since`, or all of it, as a buffer of kind 1
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn changes_since(
        &self,
        since: Option<FfiPageVersion>,
    ) -> Result<PageChanges, FfiPageEditError> {
        self.read(|page| PageChanges(rmapi::views::page::encode(page, since.map(Into::into))))
    }

    /// all the page shows, as a buffer of kind 1: [`changes_since`](Self::changes_since)
    /// of nothing, with no argument to carry across
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn shown(&self) -> Result<PageChanges, FfiPageEditError> {
        self.read(|page| PageChanges(rmapi::views::page::encode(page, None)))
    }

    /// the page's layers, with all it shows
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn snapshot(&self) -> Result<FfiPageSnapshot, FfiPageEditError> {
        self.read(|page| FfiPageSnapshot {
            layers: page
                .layers()
                .map(|layer| FfiLayer {
                    id: layer.id(),
                    name: layer.name().to_owned(),
                    visible: layer.is_visible(),
                    current: layer.is_current(),
                    strokes: layer
                        .strokes()
                        .map(|stroke| stroke.slot().to_raw())
                        .collect(),
                    highlights: layer
                        .highlights()
                        .map(|highlight| highlight.slot().to_raw())
                        .collect(),
                })
                .collect(),
            shown: PageChanges(rmapi::views::page::encode(page, None)),
        })
    }

    /// the page as a `.rm` file
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn to_bytes(&self) -> Result<Bytes, FfiPageEditError> {
        self.read(|page| Bytes::of(page.to_bytes()))
    }

    /// the stroke `slot` names, if it names one
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn stroke(&self, slot: u64) -> Result<Option<FfiStroke>, FfiPageEditError> {
        self.read(|page| stroke_of(page, slot))
    }

    /// the highlight `slot` names, if it names one
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn highlight(&self, slot: u64) -> Result<Option<FfiDrawnHighlight>, FfiPageEditError> {
        self.read(|page| {
            page.highlight(Slot::from_raw(slot))
                .map(|found| FfiDrawnHighlight {
                    slot,
                    id: found.id(),
                    highlight: found.highlight().into(),
                })
        })
    }

    /// the typed text, if the page has any
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn text(&self) -> Result<Option<FfiText>, FfiPageEditError> {
        self.read(|page| {
            page.text().map(|text| {
                let text_box = text.text_box();
                FfiText {
                    text: text.chars().collect(),
                    x: text_box.x,
                    y: text_box.y,
                    width: text_box.width,
                    width_setting: text.width_setting().map(TextWidth::code),
                    formats: text
                        .formats()
                        .map(|(at, format)| FfiFormatMark {
                            offset: at.to_raw() as u64,
                            code: format.code(),
                        })
                        .collect(),
                    paragraphs: text
                        .paragraph_styles()
                        .map(|(start, style)| FfiParagraph {
                            start: start.to_raw() as u64,
                            style: style.map(ParagraphStyle::code),
                        })
                        .collect(),
                }
            })
        })
    }

    /// the page's size in device pixels, if it records one
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn paper_size(&self) -> Result<Option<FfiPaperSize>, FfiPageEditError> {
        self.read(|page| {
            page.paper_size()
                .map(|(width, height)| FfiPaperSize { width, height })
        })
    }

    /// the smallest rectangle holding everything on the page, as the core's
    /// `Page::content_bounds` gives it, or `None` for a page with nothing on it
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn content_bounds(&self) -> Result<Option<FfiBounds>, FfiPageEditError> {
        self.read(|page| {
            page.content_bounds().map(|bounds| FfiBounds {
                min_x: bounds.min_x,
                min_y: bounds.min_y,
                max_x: bounds.max_x,
                max_y: bounds.max_y,
            })
        })
    }

    /// the `.rm` format version the page is written in: 3, 5 or 6
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn format_version(&self) -> Result<u8, FfiPageEditError> {
        self.read(Page::format_version)
    }

    /// the screen the page was drawn on, upright, in its pixels: the size it records, or the
    /// reMarkable 2's for a page that records none
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn screen(&self) -> Result<FfiPaperSize, FfiPageEditError> {
        self.read(|page| {
            let (width, height) = page.screen();
            FfiPaperSize { width, height }
        })
    }

    /// the page's size as a document standing `orientation`, as the file spells it, shows it
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn size(&self, orientation: String) -> Result<FfiPageSize, FfiPageEditError> {
        let orientation = crate::files::spelled::<Orientation>(orientation);
        self.read(|page| {
            let size = page.size(&orientation);
            FfiPageSize {
                width: size.width(),
                height: size.height(),
                page_height: size.page_height(),
            }
        })
    }

    /// how the page's coordinates land on the page shown standing `orientation`, as the file
    /// spells it, over `over`, or `None` over a document page whose size is not a finite
    /// number above 0
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn frame(
        &self,
        orientation: String,
        over: FfiOver,
    ) -> Result<Option<Arc<FfiTransform>>, FfiPageEditError> {
        let orientation = crate::files::spelled::<Orientation>(orientation);
        self.read(|page| {
            page.frame(&orientation, over.into())
                .map(|transform| Arc::new(FfiTransform(transform)))
        })
    }

    /// what places the page's points on the page as it is shown
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn geometry(&self) -> Result<Arc<FfiPageGeometry>, FfiPageEditError> {
        self.read(|page| Arc::new(FfiPageGeometry(page.geometry())))
    }

    /// the installs the page's author table lists
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn authors(&self) -> Result<Vec<InstallId>, FfiPageEditError> {
        self.read(|page| page.authors().collect())
    }

    /// whether the page can only be read
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn is_read_only(&self) -> Result<bool, FfiPageEditError> {
        self.read(Page::is_read_only)
    }

    /// why the page's items give no order, if they do not
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn damage(&self) -> Result<Option<FfiResolveError>, FfiPageEditError> {
        self.read(|page| page.damage().map(Into::into))
    }

    /// the version 3 or 5 page as read, or none for a version 6 page
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn legacy(&self) -> Result<Option<FfiLegacyPage>, FfiPageEditError> {
        self.read(|page| page.legacy().and_then(crate::blocks::legacy))
    }

    /// the page as blocks, which are none for a version 3 or 5 page
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn to_blocks(&self) -> Result<FfiBlocksPage, FfiPageEditError> {
        self.read(|page| crate::blocks::held(page.to_blocks()))
    }

    /// 3 or 5 for a page of that version, which can only be read
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn legacy_version(&self) -> Result<Option<u8>, FfiPageEditError> {
        self.read(|page| page.legacy().map(|legacy| legacy.version.number()))
    }

    /// whether the page has layer `layer`
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn has_layer(&self, layer: LayerId) -> Result<bool, FfiPageEditError> {
        self.read(|page| page.layer(layer).is_some())
    }

    /// whether `slot` names a stroke or highlight of `layer`, erased or not
    ///
    /// # Errors
    /// `Released` if the page was released.
    pub fn layer_contains(&self, layer: LayerId, slot: u64) -> Result<bool, FfiPageEditError> {
        self.read(|page| {
            page.layer(layer)
                .is_some_and(|found| found.contains(Slot::from_raw(slot)))
        })
    }

    /// the layer to draw on, made if the page has none
    ///
    /// # Errors
    /// `FfiPageEditError` if the page refuses it.
    pub fn drawing_layer(&self, install: Option<InstallId>) -> Result<LayerId, FfiPageEditError> {
        self.edit(install, |page| Ok(page.drawing_layer()?.id()))
    }

    /// add a layer after the page's last one
    ///
    /// # Errors
    /// `FfiPageEditError` if the page refuses it.
    pub fn add_layer(
        &self,
        install: Option<InstallId>,
        name: String,
    ) -> Result<LayerId, FfiPageEditError> {
        self.edit(install, |page| Ok(page.add_layer(&name)?.id()))
    }

    /// draw the strokes of a buffer of kind 2 on `layer`, returning their slots
    ///
    /// # Errors
    /// `BadStrokes` for a buffer that is not one, and `FfiPageEditError` if the page refuses
    /// them; then none is drawn.
    pub fn add_strokes(
        &self,
        install: Option<InstallId>,
        layer: LayerId,
        at: FfiAt,
        strokes: Bytes,
    ) -> Result<Vec<u64>, FfiPageEditError> {
        let read = rmapi::views::strokes::decode(&strokes.0).map_err(|error| {
            FfiPageEditError::BadStrokes {
                description: error.to_string(),
            }
        })?;
        self.edit_layer(install, layer, |found| {
            let slots = found.add_strokes(
                at.into(),
                read.iter().map(rmapi::views::strokes::StrokeBuf::as_stroke),
            )?;
            Ok(slots.map(Slot::to_raw).collect())
        })
    }

    /// add a highlight to `layer`, returning its slot
    ///
    /// # Errors
    /// `FfiPageEditError` if the page refuses it.
    pub fn add_highlight(
        &self,
        install: Option<InstallId>,
        layer: LayerId,
        at: FfiAt,
        highlight: FfiHighlight,
    ) -> Result<u64, FfiPageEditError> {
        self.edit_layer(install, layer, |found| {
            Ok(found.add_highlight(at.into(), highlight.into())?.to_raw())
        })
    }

    /// erase strokes and highlights of `layer`, all or none
    ///
    /// # Errors
    /// `FfiPageEditError` if the page refuses it.
    pub fn erase(
        &self,
        install: Option<InstallId>,
        layer: LayerId,
        slots: Vec<u64>,
    ) -> Result<(), FfiPageEditError> {
        self.edit_layer(install, layer, |found| {
            found.erase(slots.into_iter().map(Slot::from_raw))
        })
    }

    /// rename `layer`
    ///
    /// # Errors
    /// `FfiPageEditError` if the page refuses it.
    pub fn rename_layer(
        &self,
        install: Option<InstallId>,
        layer: LayerId,
        name: String,
    ) -> Result<(), FfiPageEditError> {
        self.edit_layer(install, layer, |found| found.rename(&name))
    }

    /// show or hide `layer`
    ///
    /// # Errors
    /// `FfiPageEditError` if the page refuses it.
    pub fn set_layer_visible(
        &self,
        install: Option<InstallId>,
        layer: LayerId,
        visible: bool,
    ) -> Result<(), FfiPageEditError> {
        self.edit_layer(install, layer, |found| found.set_visible(visible))
    }

    /// make `layer` the page's selected layer
    ///
    /// # Errors
    /// `FfiPageEditError` if the page refuses it.
    pub fn make_layer_current(
        &self,
        install: Option<InstallId>,
        layer: LayerId,
    ) -> Result<(), FfiPageEditError> {
        #[expect(
            clippy::redundant_closure_for_method_calls,
            reason = "the method's lifetime is not general enough to pass by name"
        )]
        self.edit_layer(install, layer, |found| found.make_current())
    }

    /// whether the page has typed text, after adding empty text in the box tablet `model`
    /// gives it when `model` is given and the page has none
    ///
    /// # Errors
    /// `FfiPageEditError` if the page refuses it.
    pub fn text_or_create(
        &self,
        install: Option<InstallId>,
        model: Option<FfiDeviceModel>,
    ) -> Result<bool, FfiPageEditError> {
        if let Some(model) = model {
            self.edit(install, |page| {
                page.text().or_create(model.into())?;
                Ok(true)
            })
        } else {
            self.read(|page| page.text().is_some())
        }
    }

    /// replace the typed text from `start` to `end`, in UTF-16 code units, with `text`
    ///
    /// # Errors
    /// `FfiPageEditError` if the page refuses it.
    pub fn replace_text(
        &self,
        install: Option<InstallId>,
        start: u64,
        end: u64,
        text: String,
    ) -> Result<(), FfiPageEditError> {
        self.edit_text(install, |found| {
            found.replace(offset(start)..offset(end), &text)
        })
    }

    /// insert `text` at `at` in `format`, as a tablet writes a word typed in it
    ///
    /// # Errors
    /// `FfiPageEditError` if the page refuses it.
    pub fn insert_formatted(
        &self,
        install: Option<InstallId>,
        at: u64,
        text: String,
        format: FfiTextFormat,
    ) -> Result<(), FfiPageEditError> {
        let format = match format {
            FfiTextFormat::Bold => TextFormat::Bold,
            FfiTextFormat::Italic => TextFormat::Italic,
        };
        self.edit_text(install, |found| {
            found.insert_formatted(offset(at), &text, format)
        })
    }

    /// insert one inline format code at `at`, after another there
    ///
    /// # Errors
    /// `FfiPageEditError` if the page refuses it.
    pub fn insert_format(
        &self,
        install: Option<InstallId>,
        at: u64,
        code: u32,
    ) -> Result<(), FfiPageEditError> {
        self.edit_text(install, |found| {
            found.insert_format(offset(at), InlineFormat::from_code(code))
        })
    }

    /// set the typed text's width setting, by its code
    ///
    /// # Errors
    /// `FfiPageEditError` if the page refuses it.
    pub fn set_text_width(
        &self,
        install: Option<InstallId>,
        code: u8,
    ) -> Result<(), FfiPageEditError> {
        let setting = TextWidth::from_code(code);
        self.edit_text(install, |found| found.set_width(setting))
    }

    /// set the style of the paragraph holding `at`, by its code
    ///
    /// # Errors
    /// `FfiPageEditError` if the page refuses it.
    pub fn set_paragraph_style(
        &self,
        install: Option<InstallId>,
        at: u64,
        code: u8,
    ) -> Result<(), FfiPageEditError> {
        self.edit_text(install, |found| {
            found.set_paragraph_style(offset(at), ParagraphStyle::from_code(code))
        })
    }

    /// the document's reference, as of the read or the last push or pull, for a client's page
    pub fn held_item(&self) -> Option<FfiRef> {
        match &*self.lock() {
            PageHolder::Client(page) => Some(document_ref(page)),
            PageHolder::Pushing(_, item) => Some(*item),
            PageHolder::Plain(_) | PageHolder::Open(_) | PageHolder::Released => None,
        }
    }

    /// push a client's page as the core's `ClientFile::push` does, giving the document's new
    /// reference
    ///
    /// # Errors
    /// `FfiPushError` as the core's push fails; the page and its reference are then left as
    /// they were.
    #[expect(
        clippy::result_large_err,
        reason = "an error crosses to the host by value, so a box would only add a step"
    )]
    pub async fn push(
        &self,
        on_conflict: crate::client::FfiOnConflict,
    ) -> Result<FfiHeldRun, crate::error::FfiPushError> {
        let Some(mut taken) = self.take_client() else {
            return Ok(self.refusal());
        };
        let Some(page) = taken.page() else {
            return Ok(FfiHeldRun::NotHeld);
        };
        page.push(on_conflict.into()).await?;
        Ok(FfiHeldRun::Ran {
            item: document_ref(page),
        })
    }

    /// merge a client's page's edits onto the account's copy, as the core's `ClientFile::pull`
    /// does, giving the document's reference as the account lists it now
    ///
    /// # Errors
    /// `FfiPullError` as the core's pull fails; the page and its reference are then left as
    /// they were.
    #[expect(
        clippy::result_large_err,
        reason = "an error crosses to the host by value, so a box would only add a step"
    )]
    pub async fn pull(&self) -> Result<FfiHeldRun, crate::error::FfiPullError> {
        let Some(mut taken) = self.take_client() else {
            return Ok(self.refusal());
        };
        let Some(page) = taken.page() else {
            return Ok(FfiHeldRun::NotHeld);
        };
        page.pull().await?;
        Ok(FfiHeldRun::Ran {
            item: document_ref(page),
        })
    }

    /// let a client's page go from its client, as the core's `ClientFile::into_inner` does,
    /// giving the document's reference and the page on its own, and leaving this released
    pub fn into_inner(&self) -> FfiHeldPage {
        let mut holder = self.lock();
        match std::mem::replace(&mut *holder, PageHolder::Released) {
            PageHolder::Client(page) => {
                let item = document_ref(&page);
                let (_, _, page) = page.into_inner();
                FfiHeldPage::Ran {
                    item,
                    page: Self::holding(PageHolder::Plain(page)),
                }
            }
            other => {
                let running = matches!(other, PageHolder::Pushing(..));
                *holder = other;
                if running {
                    FfiHeldPage::Running
                } else {
                    FfiHeldPage::NotHeld
                }
            }
        }
    }

    /// let a client's page go, so the client can hand it out again; a page on its own or
    /// already released is left as it is, and a library's open page is closed by its library
    pub fn release(&self) {
        let mut holder = self.lock();
        if matches!(&*holder, PageHolder::Client(_) | PageHolder::Pushing(..)) {
            *holder = PageHolder::Released;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::{FfiAt, FfiPage, FfiPageEditError, PageHolder};
    use crate::bytes::Bytes;
    use crate::files::FfiDeviceModel;
    use rmapi::files::page::InstallId;

    fn install() -> InstallId {
        InstallId::parse("5c3d2e1f-0a9b-4c8d-9e7f-6a5b4c3d2e1f").unwrap()
    }

    #[test]
    fn a_page_on_its_own_is_edited_as_the_install_it_is_given() {
        let page = FfiPage::blank(FfiDeviceModel::Rm110);
        assert!(matches!(
            page.drawing_layer(None),
            Err(FfiPageEditError::NoInstall { .. })
        ));
        let layer = page.drawing_layer(Some(install())).unwrap();
        let strokes = rmapi::views::strokes::encode(&[]);
        let slots = page
            .add_strokes(Some(install()), layer, FfiAt::End, Bytes::of(strokes))
            .unwrap();
        assert_eq!(slots, Vec::<u64>::new());
        assert_eq!(page.authors().unwrap(), vec![install()]);
    }

    #[test]
    fn a_released_page_refuses_every_call() {
        let page = FfiPage::blank(FfiDeviceModel::Rm110);
        assert!(matches!(page.take(), PageHolder::Plain(_)));
        assert!(matches!(
            page.to_bytes(),
            Err(FfiPageEditError::Released { .. })
        ));
    }

    #[test]
    fn a_page_merged_with_itself_is_the_same_page() {
        let page = FfiPage::blank(FfiDeviceModel::Rm110);
        let before = page.to_bytes().unwrap();
        page.merge(std::sync::Arc::clone(&page)).unwrap();
        assert_eq!(page.to_bytes().unwrap(), before);
    }
}
