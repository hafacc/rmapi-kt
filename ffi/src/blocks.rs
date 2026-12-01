//! the blocks of a version 6 page, what they resolve to, and version 3 and 5 pages, as uniffi
//! records
//!
//! Each core type has a record here, made from it and back. A generic core type has one record
//! for each value it holds, a register's id and value are a record of their own, and the scene
//! tree crosses as a list of nodes that name their children by index, since a record cannot
//! hold itself.

use rmapi::files::page::blocks::{
    Anchor, AuthorId, Block, BlockBody, BlocksPage, CrdtId, FloatPoint, HEADER_LENGTH, LwwValue,
    MigrationInfo, NodeItem, PackedPoint, PageInfo, Points, RootText, Scene, SceneInfo, SceneItem,
    SceneNode, SceneTree, SequenceItem, Stroke, StyleValue, TextRun, TextStyle, TreeNode, Unparsed,
    UnparsedItem, WireHighlight, WireString,
};
use rmapi::files::page::{
    Color, InstallId, LegacyLayer, LegacyPage, LegacyStroke, LegacyVersion, MAX_BLOCKS,
    MAX_NESTING, MAX_TEXT_CHARS, ParagraphStyle, Pen, Rectangle,
};

use crate::conflict::{FfiCrdtId, FfiResolveError};
use crate::error::family;
use crate::page::{FfiPaperSize, FfiReadError, FfiRectangle};

impl From<FfiCrdtId> for CrdtId {
    fn from(id: FfiCrdtId) -> Self {
        Self::new(id.author, id.counter)
    }
}

impl From<Rectangle> for FfiRectangle {
    fn from(rectangle: Rectangle) -> Self {
        let Rectangle {
            x,
            y,
            width,
            height,
        } = rectangle;
        Self {
            x,
            y,
            width,
            height,
        }
    }
}

impl From<FfiRectangle> for Rectangle {
    fn from(rectangle: FfiRectangle) -> Self {
        let FfiRectangle {
            x,
            y,
            width,
            height,
        } = rectangle;
        Self {
            x,
            y,
            width,
            height,
        }
    }
}

/// a [`WireString`]
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiWireString {
    /// the text
    pub text: String,
    /// the byte stored beside it
    pub is_ascii: u8,
}

impl From<WireString> for FfiWireString {
    fn from(string: WireString) -> Self {
        Self {
            text: string.text,
            is_ascii: string.is_ascii,
        }
    }
}

impl From<FfiWireString> for WireString {
    fn from(string: FfiWireString) -> Self {
        let mut made = Self::new(string.text);
        made.is_ascii = string.is_ascii;
        made
    }
}

/// a page size in device pixels
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct FfiSize {
    /// the width
    pub width: f64,
    /// the height
    pub height: f64,
}

impl From<(f64, f64)> for FfiSize {
    fn from((width, height): (f64, f64)) -> Self {
        Self { width, height }
    }
}

impl From<FfiSize> for (f64, f64) {
    fn from(size: FfiSize) -> Self {
        (size.width, size.height)
    }
}

/// a [`LwwValue`] record of each value, made from the core's and back
macro_rules! registers {
    ($($(#[$doc:meta])* $name:ident($ffi:ty, $core:ty) [$($extra:ident),*];)*) => {
        $(
            $(#[$doc])*
            #[derive(Debug, Clone, PartialEq, $($extra,)* uniffi::Record)]
            pub struct $name {
                /// the id of the write that set it
                pub timestamp: FfiCrdtId,
                /// the value
                pub value: $ffi,
            }

            impl From<LwwValue<$core>> for $name {
                fn from(value: LwwValue<$core>) -> Self {
                    Self {
                        timestamp: value.timestamp.into(),
                        value: value.value.into(),
                    }
                }
            }

            impl From<$name> for LwwValue<$core> {
                fn from(value: $name) -> Self {
                    Self {
                        timestamp: value.timestamp.into(),
                        value: value.value.into(),
                    }
                }
            }
        )*
    };
}

registers! {
    /// a register of a string
    FfiLwwString(FfiWireString, WireString) [Eq];
    /// a register of a bool
    FfiLwwBool(bool, bool) [Eq, Copy];
    /// a register of an id
    FfiLwwId(FfiCrdtId, CrdtId) [Eq, Copy];
    /// a register of a byte
    FfiLwwByte(u8, u8) [Eq, Copy];
    /// a register of a float
    FfiLwwFloat(f32, f32) [Copy];
    /// a register of a rectangle
    FfiLwwRectangle(FfiRectangle, Rectangle) [Copy];
    /// a register of a size
    FfiLwwSize(FfiSize, (f64, f64)) [Copy];
    /// a register of a paragraph style
    FfiLwwStyle(FfiStyleValue, StyleValue) [Eq, Copy];
}

/// a [`StyleValue`]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiStyleValue {
    /// the byte before the style
    pub marker: u8,
    /// the style code
    pub style: u8,
}

impl From<StyleValue> for FfiStyleValue {
    fn from(value: StyleValue) -> Self {
        Self {
            marker: value.marker,
            style: value.style.code(),
        }
    }
}

impl From<FfiStyleValue> for StyleValue {
    fn from(value: FfiStyleValue) -> Self {
        Self {
            marker: value.marker,
            style: ParagraphStyle::from_code(value.style),
        }
    }
}

/// a [`SequenceItem`] or [`SceneItem`] record of each value, made from the core's and back
macro_rules! items {
    ($($(#[$doc:meta])* $name:ident($ffi:ty, $core:ty $(, $parent:ident)?) [$($extra:ident),*];)*) => {
        $(
            $(#[$doc])*
            #[derive(Debug, Clone, PartialEq, $($extra,)* uniffi::Record)]
            pub struct $name {
                $(
                    /// the node whose sequence this is in
                    pub $parent: FfiCrdtId,
                )?
                /// the item's own id
                pub item_id: FfiCrdtId,
                /// the neighbor to its left at insertion
                pub left_id: FfiCrdtId,
                /// the neighbor to its right at insertion
                pub right_id: FfiCrdtId,
                /// how many ids an erased item takes
                pub deleted_length: u32,
                /// the value, or none for an erased item
                pub value: Option<$ffi>,
            }

            impl $name {
                fn element(item: SequenceItem<$core>) -> Self {
                    Self {
                        $($parent: CrdtId::END.into(),)?
                        item_id: item.item_id.into(),
                        left_id: item.left_id.into(),
                        right_id: item.right_id.into(),
                        deleted_length: item.deleted_length,
                        value: item.value.map(<$ffi>::from),
                    }
                }

                fn core_element(self) -> SequenceItem<$core> {
                    SequenceItem {
                        item_id: self.item_id.into(),
                        left_id: self.left_id.into(),
                        right_id: self.right_id.into(),
                        deleted_length: self.deleted_length,
                        value: self.value.map(<$core>::from),
                    }
                }
            }
        )*
    };
}

/// the part of an item record its parent is in
macro_rules! scene_items {
    ($($name:ident($core:ty);)*) => {
        $(
            impl From<SceneItem<$core>> for $name {
                fn from(item: SceneItem<$core>) -> Self {
                    let mut made = Self::element(item.item);
                    made.parent_id = item.parent_id.into();
                    made
                }
            }

            impl From<$name> for SceneItem<$core> {
                fn from(item: $name) -> Self {
                    Self {
                        parent_id: item.parent_id.into(),
                        item: item.core_element(),
                    }
                }
            }
        )*
    };
}

items! {
    /// a highlight's item in a node
    FfiHighlightItem(FfiWireHighlight, WireHighlight, parent_id) [];
    /// a child node's item in a node, whose value is the child
    FfiGroupItem(FfiCrdtId, CrdtId, parent_id) [Eq, Copy];
    /// a stroke's item in a node
    FfiStrokeItem(FfiBlockStroke, Stroke, parent_id) [];
    /// an item in a node with an undecoded value
    FfiUnparsedSceneItem(FfiUnparsedItem, UnparsedItem, parent_id) [Eq];
    /// a run of the typed text
    FfiTextRunItem(FfiTextRun, TextRun) [Eq];
}

scene_items! {
    FfiHighlightItem(WireHighlight);
    FfiGroupItem(CrdtId);
    FfiStrokeItem(Stroke);
    FfiUnparsedSceneItem(UnparsedItem);
}

/// an [`UnparsedItem`]
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiUnparsedItem {
    /// the value's type byte
    pub item_type: u8,
    /// the value
    pub data: Vec<u8>,
}

impl From<UnparsedItem> for FfiUnparsedItem {
    fn from(item: UnparsedItem) -> Self {
        Self {
            item_type: item.item_type,
            data: item.data,
        }
    }
}

impl From<FfiUnparsedItem> for UnparsedItem {
    fn from(item: FfiUnparsedItem) -> Self {
        Self {
            item_type: item.item_type,
            data: item.data,
        }
    }
}

/// a [`TextRun`]
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiTextRun {
    /// the text, empty for a format code
    pub text: FfiWireString,
    /// an inline format code
    pub format: Option<u32>,
}

impl From<TextRun> for FfiTextRun {
    fn from(run: TextRun) -> Self {
        Self {
            text: run.text.into(),
            format: run.format,
        }
    }
}

impl From<FfiTextRun> for TextRun {
    fn from(run: FfiTextRun) -> Self {
        Self {
            text: run.text.into(),
            format: run.format,
        }
    }
}

/// a [`WireHighlight`]
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiWireHighlight {
    /// the offset into the underlying text, if any
    pub start: Option<u32>,
    /// the length, if any
    pub length: Option<u32>,
    /// the color code
    pub color: u32,
    /// the highlighted text
    pub text: FfiWireString,
    /// the rectangles
    pub rectangles: Vec<FfiRectangle>,
    /// the color as `0xAARRGGBB`, if any
    pub color_rgba: Option<u32>,
}

impl From<WireHighlight> for FfiWireHighlight {
    fn from(highlight: WireHighlight) -> Self {
        Self {
            start: highlight.start,
            length: highlight.length,
            color: highlight.color.code(),
            text: highlight.text.into(),
            rectangles: highlight.rectangles.into_iter().map(Into::into).collect(),
            color_rgba: highlight.color_rgba,
        }
    }
}

impl From<FfiWireHighlight> for WireHighlight {
    fn from(highlight: FfiWireHighlight) -> Self {
        let mut made = Self::new(
            Color::from_code(highlight.color),
            highlight.text.into(),
            highlight.rectangles.into_iter().map(Into::into).collect(),
        );
        made.start = highlight.start;
        made.length = highlight.length;
        made.color_rgba = highlight.color_rgba;
        made
    }
}

/// a [`Stroke`] as a block stores it
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiBlockStroke {
    /// the pen code
    pub pen: u32,
    /// the color code
    pub color: u32,
    /// the pen size it was drawn at
    pub thickness_scale: f64,
    /// how far along the stroke its first point lies
    pub starting_length: f32,
    /// the sampled points
    pub points: FfiPoints,
    /// the stroke's timestamp, if any
    pub timestamp_id: Option<FfiCrdtId>,
    /// the stroke's move id, if any
    pub move_id: Option<FfiCrdtId>,
    /// the color as `0xAARRGGBB`, if any
    pub color_rgba: Option<u32>,
}

impl From<Stroke> for FfiBlockStroke {
    fn from(stroke: Stroke) -> Self {
        Self {
            pen: stroke.pen.code(),
            color: stroke.color.code(),
            thickness_scale: stroke.thickness_scale,
            starting_length: stroke.starting_length,
            points: stroke.points.into(),
            timestamp_id: stroke.timestamp_id.map(Into::into),
            move_id: stroke.move_id.map(Into::into),
            color_rgba: stroke.color_rgba,
        }
    }
}

impl From<FfiBlockStroke> for Stroke {
    fn from(stroke: FfiBlockStroke) -> Self {
        let mut made = Self::new(
            Pen::from_code(stroke.pen),
            Color::from_code(stroke.color),
            stroke.points.into(),
        );
        made.thickness_scale = stroke.thickness_scale;
        made.starting_length = stroke.starting_length;
        made.timestamp_id = stroke.timestamp_id.map(Into::into);
        made.move_id = stroke.move_id.map(Into::into);
        made.color_rgba = stroke.color_rgba;
        made
    }
}

/// a stroke's [`Points`]
#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum FfiPoints {
    /// six floats per point, in version 1 blocks
    Float {
        /// the points
        points: Vec<FfiFloatPoint>,
    },
    /// packed points, in blocks of version 2 and later
    Packed {
        /// the points
        points: Vec<FfiPackedPoint>,
    },
}

impl From<Points> for FfiPoints {
    fn from(points: Points) -> Self {
        match points {
            Points::Packed(points) => Self::Packed {
                points: points.iter().map(FfiPackedPoint::from).collect(),
            },
            Points::Float(points) => Self::Float {
                points: points.iter().map(FfiFloatPoint::from).collect(),
            },
            // a newer core's encoding, which this binding reads as positions
            other => Self::Float {
                points: other
                    .xy()
                    .map(|(x, y)| FfiFloatPoint {
                        x,
                        y,
                        speed: 0.0,
                        direction: 0.0,
                        width: 0.0,
                        pressure: 0.0,
                    })
                    .collect(),
            },
        }
    }
}

impl From<FfiPoints> for Points {
    fn from(points: FfiPoints) -> Self {
        match points {
            FfiPoints::Float { points } => {
                Self::Float(points.into_iter().map(FloatPoint::from).collect())
            }
            FfiPoints::Packed { points } => {
                Self::Packed(points.into_iter().map(PackedPoint::from).collect())
            }
        }
    }
}

/// a [`FloatPoint`]
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct FfiFloatPoint {
    /// the horizontal position
    pub x: f32,
    /// the vertical position
    pub y: f32,
    /// the pen's speed
    pub speed: f32,
    /// the pen's direction
    pub direction: f32,
    /// the line's width
    pub width: f32,
    /// the pen's pressure
    pub pressure: f32,
}

impl From<&FloatPoint> for FfiFloatPoint {
    fn from(point: &FloatPoint) -> Self {
        Self {
            x: point.x,
            y: point.y,
            speed: point.speed,
            direction: point.direction,
            width: point.width,
            pressure: point.pressure,
        }
    }
}

impl From<FfiFloatPoint> for FloatPoint {
    fn from(point: FfiFloatPoint) -> Self {
        Self {
            x: point.x,
            y: point.y,
            speed: point.speed,
            direction: point.direction,
            width: point.width,
            pressure: point.pressure,
        }
    }
}

/// a [`PackedPoint`]
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct FfiPackedPoint {
    /// the horizontal position
    pub x: f32,
    /// the vertical position
    pub y: f32,
    /// the pen's speed, scaled
    pub speed: u16,
    /// the line's width, scaled
    pub width: u16,
    /// the pen's direction, scaled
    pub direction: u8,
    /// the pen's pressure, scaled
    pub pressure: u8,
}

impl From<&PackedPoint> for FfiPackedPoint {
    fn from(point: &PackedPoint) -> Self {
        Self {
            x: point.x,
            y: point.y,
            speed: point.speed,
            width: point.width,
            direction: point.direction,
            pressure: point.pressure,
        }
    }
}

impl From<FfiPackedPoint> for PackedPoint {
    fn from(point: FfiPackedPoint) -> Self {
        Self {
            x: point.x,
            y: point.y,
            speed: point.speed,
            width: point.width,
            direction: point.direction,
            pressure: point.pressure,
        }
    }
}

/// a [`MigrationInfo`]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiMigrationInfo {
    /// the migration's id
    pub migration_id: FfiCrdtId,
    /// whether the migration ran on the device
    pub is_device: bool,
    /// a flag whose meaning is unconfirmed
    pub unknown_flag: Option<bool>,
}

/// a [`SceneTree`]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiSceneTree {
    /// the tree entry's id
    pub tree_id: FfiCrdtId,
    /// the node it describes
    pub node_id: FfiCrdtId,
    /// whether this updates an earlier entry
    pub is_update: bool,
    /// the parent node
    pub parent_id: FfiCrdtId,
}

/// a [`TreeNode`]
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiTreeNode {
    /// the node
    pub node_id: FfiCrdtId,
    /// the layer name
    pub label: FfiLwwString,
    /// whether the layer is shown
    pub visible: FfiLwwBool,
    /// where the node is anchored, if anywhere
    pub anchor: Option<FfiAnchor>,
}

/// an [`Anchor`]
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct FfiAnchor {
    /// the node anchored to
    pub id: FfiLwwId,
    /// the anchor type
    pub kind: FfiLwwByte,
    /// the anchor threshold
    pub threshold: FfiLwwFloat,
    /// the anchor's horizontal origin
    pub origin_x: FfiLwwFloat,
}

/// a [`RootText`]
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiRootText {
    /// the block's id
    pub block_id: FfiCrdtId,
    /// the text as runs
    pub items: Vec<FfiTextRunItem>,
    /// paragraph styles
    pub styles: Vec<FfiTextStyle>,
    /// the text box's left edge
    pub pos_x: f64,
    /// the text box's top edge
    pub pos_y: f64,
    /// the text box's width
    pub width: f32,
    /// the width with the id of the write that set it, if written
    pub stamped_width: Option<FfiLwwFloat>,
}

/// a [`TextStyle`]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiTextStyle {
    /// the character the paragraph starts after
    pub char_id: FfiCrdtId,
    /// the style
    pub style: FfiLwwStyle,
}

/// an [`AuthorId`]
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiAuthorId {
    /// the uuid as the page stores it
    pub uuid: Vec<u8>,
    /// the author number
    pub author: u16,
}

impl From<AuthorId> for FfiAuthorId {
    fn from(row: AuthorId) -> Self {
        Self {
            uuid: row.uuid.to_vec(),
            author: row.author,
        }
    }
}

/// a [`PageInfo`]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiPageInfo {
    /// how many times the page has been loaded
    pub loads_count: u32,
    /// how many times the page has been merged
    pub merges_count: u32,
    /// the number of typed characters
    pub text_chars_count: u32,
    /// the number of typed lines
    pub text_lines_count: u32,
    /// the type-folio use count, if any
    pub type_folio_use_count: Option<u32>,
}

/// a [`SceneInfo`]
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct FfiSceneInfo {
    /// the selected layer
    pub current_layer: FfiLwwId,
    /// whether the template is shown, if set
    pub background_visible: Option<FfiLwwBool>,
    /// whether the underlying document is shown, if set
    pub root_document_visible: Option<FfiLwwBool>,
    /// the page size as whole numbers, if written
    pub paper_size: Option<FfiPaperSize>,
    /// a rectangle of unconfirmed meaning, if written
    pub unidentified_rectangle: Option<FfiLwwRectangle>,
    /// the page size, if written
    pub paper_size_f64: Option<FfiSize>,
    /// the page size with the id of the write that set it, if written
    pub stamped_paper_size: Option<FfiLwwSize>,
    /// the byte of the typed text's width setting, if written
    pub text_width_setting: Option<FfiLwwByte>,
}

/// an [`Unparsed`] block
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiUnparsed {
    /// the type byte
    pub block_type: u8,
    /// the body
    pub data: Vec<u8>,
    /// the length the header declared, if it ran past the end of the file
    pub declared_length: Option<u32>,
}

/// a [`BlockBody`]
#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum FfiBlockBody {
    /// `0x00`
    MigrationInfo {
        /// the record
        value: FfiMigrationInfo,
    },
    /// `0x01`
    SceneTree {
        /// the entry
        value: FfiSceneTree,
    },
    /// `0x02`
    TreeNode {
        /// the registers
        value: FfiTreeNode,
    },
    /// `0x03`
    Highlight {
        /// the item
        value: FfiHighlightItem,
    },
    /// `0x04`
    Group {
        /// the item
        value: FfiGroupItem,
    },
    /// `0x05`
    Stroke {
        /// the item
        value: FfiStrokeItem,
    },
    /// `0x06`
    Text {
        /// the item
        value: FfiUnparsedSceneItem,
    },
    /// `0x07`
    RootText {
        /// the text
        value: FfiRootText,
    },
    /// `0x08`
    Tombstone {
        /// the item
        value: FfiUnparsedSceneItem,
    },
    /// `0x09`
    AuthorIds {
        /// the rows
        value: Vec<FfiAuthorId>,
    },
    /// `0x0a`
    PageInfo {
        /// the counts
        value: FfiPageInfo,
    },
    /// `0x0d`
    SceneInfo {
        /// the registers
        value: FfiSceneInfo,
    },
    /// a block kept as bytes
    Unparsed {
        /// the block
        value: FfiUnparsed,
    },
}

/// a [`Block`]
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiBlock {
    /// the reserved header byte
    pub reserved: u8,
    /// the oldest reader version that understands the block
    pub min_version: u8,
    /// the version that wrote it
    pub current_version: u8,
    /// the contents
    pub body: FfiBlockBody,
    /// bytes after the last field read
    pub tail: Vec<u8>,
}

/// a [`BlocksPage`]
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiBlocksPage {
    /// the header as read
    pub header: Vec<u8>,
    /// every block, in file order
    pub blocks: Vec<FfiBlock>,
    /// the bytes after the last block
    pub trailing: Vec<u8>,
}

impl From<Block> for FfiBlock {
    #[expect(clippy::too_many_lines, reason = "one arm for each type of block")]
    fn from(block: Block) -> Self {
        let body = match block.body {
            BlockBody::MigrationInfo(info) => FfiBlockBody::MigrationInfo {
                value: FfiMigrationInfo {
                    migration_id: info.migration_id.into(),
                    is_device: info.is_device,
                    unknown_flag: info.unknown_flag,
                },
            },
            BlockBody::SceneTree(tree) => FfiBlockBody::SceneTree {
                value: FfiSceneTree {
                    tree_id: tree.tree_id.into(),
                    node_id: tree.node_id.into(),
                    is_update: tree.is_update,
                    parent_id: tree.parent_id.into(),
                },
            },
            BlockBody::TreeNode(node) => FfiBlockBody::TreeNode {
                value: FfiTreeNode {
                    node_id: node.node_id.into(),
                    label: node.label.into(),
                    visible: node.visible.into(),
                    anchor: node.anchor.map(|anchor| FfiAnchor {
                        id: anchor.id.into(),
                        kind: anchor.kind.into(),
                        threshold: anchor.threshold.into(),
                        origin_x: anchor.origin_x.into(),
                    }),
                },
            },
            BlockBody::Highlight(item) => FfiBlockBody::Highlight { value: item.into() },
            BlockBody::Group(item) => FfiBlockBody::Group { value: item.into() },
            BlockBody::Stroke(item) => FfiBlockBody::Stroke { value: item.into() },
            BlockBody::Text(item) => FfiBlockBody::Text { value: item.into() },
            BlockBody::RootText(text) => FfiBlockBody::RootText {
                value: FfiRootText {
                    block_id: text.block_id.into(),
                    items: text
                        .items
                        .into_iter()
                        .map(FfiTextRunItem::element)
                        .collect(),
                    styles: text
                        .styles
                        .into_iter()
                        .map(|style| FfiTextStyle {
                            char_id: style.char_id.into(),
                            style: style.style.into(),
                        })
                        .collect(),
                    pos_x: text.pos_x,
                    pos_y: text.pos_y,
                    width: text.width,
                    stamped_width: text.stamped_width.map(Into::into),
                },
            },
            BlockBody::Tombstone(item) => FfiBlockBody::Tombstone { value: item.into() },
            BlockBody::AuthorIds(rows) => FfiBlockBody::AuthorIds {
                value: rows.into_iter().map(Into::into).collect(),
            },
            BlockBody::PageInfo(info) => FfiBlockBody::PageInfo {
                value: FfiPageInfo {
                    loads_count: info.loads_count,
                    merges_count: info.merges_count,
                    text_chars_count: info.text_chars_count,
                    text_lines_count: info.text_lines_count,
                    type_folio_use_count: info.type_folio_use_count,
                },
            },
            BlockBody::SceneInfo(info) => FfiBlockBody::SceneInfo {
                value: FfiSceneInfo {
                    current_layer: info.current_layer.into(),
                    background_visible: info.background_visible.map(Into::into),
                    root_document_visible: info.root_document_visible.map(Into::into),
                    paper_size: info
                        .paper_size
                        .map(|(width, height)| FfiPaperSize { width, height }),
                    unidentified_rectangle: info.unidentified_rectangle.map(Into::into),
                    paper_size_f64: info.paper_size_f64.map(Into::into),
                    stamped_paper_size: info.stamped_paper_size.map(Into::into),
                    text_width_setting: info.text_width_setting.map(Into::into),
                },
            },
            BlockBody::Unparsed(unparsed) => FfiBlockBody::Unparsed {
                value: FfiUnparsed {
                    block_type: unparsed.block_type,
                    data: unparsed.data,
                    declared_length: unparsed.declared_length,
                },
            },
            // a block a newer core reads, kept as the bytes it writes
            other => {
                let block_type = other.block_type();
                let written = BlocksPage::new(vec![Block {
                    body: other,
                    tail: Vec::new(),
                    ..block
                }])
                .to_bytes();
                FfiBlockBody::Unparsed {
                    value: FfiUnparsed {
                        block_type,
                        data: written
                            .get(HEADER_LENGTH + 8..)
                            .unwrap_or_default()
                            .to_vec(),
                        declared_length: None,
                    },
                }
            }
        };
        Self {
            reserved: block.reserved,
            min_version: block.min_version,
            current_version: block.current_version,
            body,
            tail: block.tail,
        }
    }
}

impl TryFrom<FfiBlock> for Block {
    type Error = String;

    #[expect(clippy::too_many_lines, reason = "one arm for each type of block")]
    fn try_from(block: FfiBlock) -> Result<Self, String> {
        let body = match block.body {
            FfiBlockBody::MigrationInfo { value } => {
                let mut made = MigrationInfo::new(value.migration_id.into(), value.is_device);
                made.unknown_flag = value.unknown_flag;
                BlockBody::MigrationInfo(made)
            }
            FfiBlockBody::SceneTree { value } => BlockBody::SceneTree(SceneTree::new(
                value.tree_id.into(),
                value.node_id.into(),
                value.is_update,
                value.parent_id.into(),
            )),
            FfiBlockBody::TreeNode { value } => {
                let mut made = TreeNode::new(
                    value.node_id.into(),
                    value.label.into(),
                    value.visible.into(),
                );
                made.anchor = value.anchor.map(|anchor| {
                    Anchor::new(
                        anchor.id.into(),
                        anchor.kind.into(),
                        anchor.threshold.into(),
                        anchor.origin_x.into(),
                    )
                });
                BlockBody::TreeNode(made)
            }
            FfiBlockBody::Highlight { value } => BlockBody::Highlight(value.into()),
            FfiBlockBody::Group { value } => BlockBody::Group(value.into()),
            FfiBlockBody::Stroke { value } => BlockBody::Stroke(value.into()),
            FfiBlockBody::Text { value } => BlockBody::Text(value.into()),
            FfiBlockBody::RootText { value } => {
                let items = value
                    .items
                    .into_iter()
                    .map(FfiTextRunItem::core_element)
                    .collect();
                let styles = value
                    .styles
                    .into_iter()
                    .map(|style| TextStyle {
                        char_id: style.char_id.into(),
                        style: style.style.into(),
                    })
                    .collect();
                let mut made = RootText::new(
                    value.block_id.into(),
                    items,
                    styles,
                    value.pos_x,
                    value.pos_y,
                    value.width,
                );
                made.stamped_width = value.stamped_width.map(Into::into);
                BlockBody::RootText(made)
            }
            FfiBlockBody::Tombstone { value } => BlockBody::Tombstone(value.into()),
            FfiBlockBody::AuthorIds { value } => BlockBody::AuthorIds(
                value
                    .into_iter()
                    .map(|row| {
                        Ok(AuthorId {
                            uuid: sixteen(&row.uuid)?,
                            author: row.author,
                        })
                    })
                    .collect::<Result<_, String>>()?,
            ),
            FfiBlockBody::PageInfo { value } => {
                let mut made = PageInfo::default();
                made.loads_count = value.loads_count;
                made.merges_count = value.merges_count;
                made.text_chars_count = value.text_chars_count;
                made.text_lines_count = value.text_lines_count;
                made.type_folio_use_count = value.type_folio_use_count;
                BlockBody::PageInfo(made)
            }
            FfiBlockBody::SceneInfo { value } => {
                let mut made = SceneInfo::new(value.current_layer.into());
                made.background_visible = value.background_visible.map(Into::into);
                made.root_document_visible = value.root_document_visible.map(Into::into);
                made.paper_size = value.paper_size.map(|size| (size.width, size.height));
                made.unidentified_rectangle = value.unidentified_rectangle.map(Into::into);
                made.paper_size_f64 = value.paper_size_f64.map(Into::into);
                made.stamped_paper_size = value.stamped_paper_size.map(Into::into);
                made.text_width_setting = value.text_width_setting.map(Into::into);
                BlockBody::SceneInfo(made)
            }
            FfiBlockBody::Unparsed { value } => BlockBody::Unparsed(Unparsed {
                block_type: value.block_type,
                data: value.data,
                declared_length: value.declared_length,
            }),
        };
        Ok(Self {
            reserved: block.reserved,
            min_version: block.min_version,
            current_version: block.current_version,
            body,
            tail: block.tail,
        })
    }
}

/// sixteen bytes of a uuid
fn sixteen(bytes: &[u8]) -> Result<[u8; 16], String> {
    <[u8; 16]>::try_from(bytes).map_err(|_| "an author's uuid is sixteen bytes".to_owned())
}

/// `page` as a record
pub(crate) fn held(page: BlocksPage) -> FfiBlocksPage {
    FfiBlocksPage {
        header: page.header().to_vec(),
        trailing: page.trailing().to_vec(),
        blocks: page.blocks.into_iter().map(Into::into).collect(),
    }
}

family! {
    /// why the host's blocks could not be written or resolved
    FfiBlocksError {
        /// the header is not a version 6 header
        Read { error: FfiReadError },
        /// the items' neighbors do not give one order
        Resolve { error: FfiResolveError },
        /// a block or header the host made is not one
        Invalid {},
    }
}

impl From<FfiReadError> for FfiBlocksError {
    fn from(error: FfiReadError) -> Self {
        Self::Read {
            description: error.to_string(),
            error,
        }
    }
}

impl From<FfiResolveError> for FfiBlocksError {
    fn from(error: FfiResolveError) -> Self {
        Self::Resolve {
            description: error.to_string(),
            error,
        }
    }
}

/// blocks of the host's
fn core_blocks(blocks: Vec<FfiBlock>) -> Result<Vec<Block>, FfiBlocksError> {
    blocks
        .into_iter()
        .map(Block::try_from)
        .collect::<Result<_, _>>()
        .map_err(|description| FfiBlocksError::Invalid { description })
}

/// read a version 6 page as its header, blocks and trailing bytes
///
/// # Errors
/// [`FfiReadError`] if the bytes are not a version 6 page.
#[uniffi::export]
pub fn blocks_read(bytes: Vec<u8>) -> Result<FfiBlocksPage, FfiReadError> {
    Ok(held(BlocksPage::read(&bytes)?))
}

/// the header a page made of blocks starts with
#[uniffi::export]
#[must_use]
pub fn blocks_header() -> Vec<u8> {
    BlocksPage::new(Vec::new()).header().to_vec()
}

/// the page as bytes
///
/// # Errors
/// [`FfiBlocksError::Read`] if the header is not a version 6 header, and `Invalid` for a header
/// of another length or a block that is not one.
#[uniffi::export]
pub fn blocks_write(page: FfiBlocksPage) -> Result<Vec<u8>, FfiBlocksError> {
    if page.header.len() != HEADER_LENGTH {
        return Err(FfiBlocksError::Invalid {
            description: "a header is the 43 bytes a page starts with".to_owned(),
        });
    }
    let mut held = BlocksPage::read(&page.header).map_err(FfiReadError::from)?;
    held.blocks = core_blocks(page.blocks)?;
    let mut bytes = held.to_bytes();
    bytes.extend_from_slice(&page.trailing);
    Ok(bytes)
}

/// what `blocks` show
///
/// # Errors
/// [`FfiBlocksError::Resolve`] if the items' neighbors do not give one order, and `Invalid` for
/// a block that is not one.
#[uniffi::export]
pub fn blocks_resolve(blocks: Vec<FfiBlock>) -> Result<FfiScene, FfiBlocksError> {
    let page = BlocksPage::new(core_blocks(blocks)?);
    let scene = page
        .resolve()
        .map_err(|error| FfiResolveError::from(&error))?;
    Ok(FfiScene::of(&scene))
}

/// the ids in `node`'s sequence of `blocks` in order, erased items included
///
/// # Errors
/// [`FfiBlocksError::Resolve`] if the items' neighbors do not give one order, and `Invalid` for
/// a block that is not one.
#[uniffi::export]
pub fn blocks_sequence(
    blocks: Vec<FfiBlock>,
    node: FfiCrdtId,
) -> Result<Vec<FfiCrdtId>, FfiBlocksError> {
    let page = BlocksPage::new(core_blocks(blocks)?);
    Ok(page
        .sequence(node.into())
        .map_err(|error| FfiResolveError::from(&error))?
        .into_iter()
        .map(Into::into)
        .collect())
}

/// the author table row giving `install` the number `author`
#[uniffi::export]
#[must_use]
pub fn author_id_of(install: InstallId, author: u16) -> FfiAuthorId {
    AuthorId::new(install, author).into()
}

/// the install id of an author table row's `uuid`, if it is sixteen bytes
#[uniffi::export]
#[must_use]
pub fn author_id_install(uuid: Vec<u8>) -> Option<InstallId> {
    let uuid = sixteen(&uuid).ok()?;
    Some(AuthorId { uuid, author: 0 }.install())
}

/// the page limits, which rmapi-kt spells out and checks against these
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiPageLimits {
    /// `MAX_NESTING`
    pub max_nesting: u64,
    /// `MAX_BLOCKS`
    pub max_blocks: u64,
    /// `MAX_TEXT_CHARS`
    pub max_text_chars: u64,
}

/// the core's page limits
#[uniffi::export]
#[must_use]
#[expect(
    clippy::missing_const_for_fn,
    reason = "uniffi exports no const function"
)]
pub fn page_limits() -> FfiPageLimits {
    FfiPageLimits {
        max_nesting: MAX_NESTING as u64,
        max_blocks: MAX_BLOCKS as u64,
        max_text_chars: MAX_TEXT_CHARS as u64,
    }
}

/// a [`Scene`], its tree as a list of nodes
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiScene {
    /// every node, the root first
    pub nodes: Vec<FfiSceneNode>,
    /// the typed text, if any
    pub text: Option<FfiSceneText>,
    /// the selected layer, if set
    pub current_layer: Option<FfiCrdtId>,
    /// whether the template is shown, if set
    pub background_visible: Option<bool>,
    /// whether the underlying document is shown, if set
    pub root_document_visible: Option<bool>,
    /// the page size in device pixels, if set
    pub paper_size: Option<FfiPaperSize>,
}

/// a [`SceneNode`]
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiSceneNode {
    /// the node's id
    pub id: FfiCrdtId,
    /// the name, if set
    pub label: Option<String>,
    /// whether it is shown, if set
    pub visible: Option<bool>,
    /// the items it holds, in order
    pub items: Vec<FfiNodeItem>,
}

/// a [`NodeItem`]
#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum FfiNodeItem {
    /// a nested node
    Node {
        /// its index among the scene's nodes
        index: u32,
    },
    /// a stroke
    Stroke {
        /// the item's id
        id: FfiCrdtId,
        /// the stroke
        stroke: FfiBlockStroke,
    },
    /// a highlight
    Highlight {
        /// the item's id
        id: FfiCrdtId,
        /// the highlight
        highlight: FfiWireHighlight,
    },
    /// a text item with an undecoded value
    Text {
        /// the item's id
        id: FfiCrdtId,
        /// the value
        value: FfiUnparsedItem,
    },
}

/// a scene's typed text
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiSceneText {
    /// the paragraphs, in order
    pub paragraphs: Vec<FfiSceneParagraph>,
    /// the text box's left edge
    pub x: f64,
    /// the text box's top edge
    pub y: f64,
    /// the text box's width
    pub width: f32,
}

/// a paragraph of a scene's typed text
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiSceneParagraph {
    /// the newline that starts it
    pub start: FfiCrdtId,
    /// its text
    pub text: String,
    /// inline format codes, each with the number of characters before it
    pub formats: Vec<FfiSceneFormat>,
    /// its style code, if set
    pub style: Option<u8>,
}

/// an inline format code of a paragraph
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiSceneFormat {
    /// the number of characters before it
    pub before: u64,
    /// the code
    pub code: u32,
}

impl FfiScene {
    fn of(scene: &Scene<'_>) -> Self {
        let mut nodes = Vec::new();
        add_node(&mut nodes, &scene.root);
        Self {
            nodes,
            text: scene.text.as_ref().map(|text| FfiSceneText {
                paragraphs: text
                    .paragraphs
                    .iter()
                    .map(|paragraph| FfiSceneParagraph {
                        start: paragraph.start.into(),
                        text: paragraph.text.clone(),
                        formats: paragraph
                            .formats
                            .iter()
                            .map(|&(before, code)| FfiSceneFormat {
                                before: before as u64,
                                code,
                            })
                            .collect(),
                        style: paragraph.style.map(ParagraphStyle::code),
                    })
                    .collect(),
                x: text.x,
                y: text.y,
                width: text.width,
            }),
            current_layer: scene.current_layer.map(Into::into),
            background_visible: scene.background_visible,
            root_document_visible: scene.root_document_visible,
            paper_size: scene
                .paper_size
                .map(|(width, height)| FfiPaperSize { width, height }),
        }
    }
}

/// add `node` and the nodes under it to `nodes`, returning its index
fn add_node(nodes: &mut Vec<FfiSceneNode>, node: &SceneNode<'_>) -> u32 {
    let index = nodes.len();
    nodes.push(FfiSceneNode {
        id: node.id.into(),
        label: node.label.map(str::to_owned),
        visible: node.visible,
        items: Vec::new(),
    });
    let items = node
        .items
        .iter()
        .filter_map(|item| {
            Some(match item {
                NodeItem::Node(child) => FfiNodeItem::Node {
                    index: add_node(nodes, child),
                },
                NodeItem::Stroke { id, stroke } => FfiNodeItem::Stroke {
                    id: (*id).into(),
                    stroke: (*stroke).clone().into(),
                },
                NodeItem::Highlight { id, highlight } => FfiNodeItem::Highlight {
                    id: (*id).into(),
                    highlight: (*highlight).clone().into(),
                },
                NodeItem::Text { id, value } => FfiNodeItem::Text {
                    id: (*id).into(),
                    value: (*value).clone().into(),
                },
                _ => return None,
            })
        })
        .collect();
    if let Some(added) = nodes.get_mut(index) {
        added.items = items;
    }
    u32::try_from(index).unwrap_or(u32::MAX)
}

/// a [`LegacyVersion`]
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiLegacyVersion {
    /// version 3
    V3,
    /// version 5
    V5,
}

impl From<FfiLegacyVersion> for LegacyVersion {
    fn from(version: FfiLegacyVersion) -> Self {
        match version {
            FfiLegacyVersion::V3 => Self::V3,
            FfiLegacyVersion::V5 => Self::V5,
        }
    }
}

/// a [`LegacyPage`]
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiLegacyPage {
    /// the header as read
    pub header: Vec<u8>,
    /// the format
    pub version: FfiLegacyVersion,
    /// the layers, back to front
    pub layers: Vec<FfiLegacyLayer>,
    /// bytes after the last layer
    pub trailing: Vec<u8>,
}

/// a [`LegacyLayer`]
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiLegacyLayer {
    /// the strokes, in drawing order
    pub strokes: Vec<FfiLegacyStroke>,
}

/// a [`LegacyStroke`]
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiLegacyStroke {
    /// the pen code
    pub pen: u32,
    /// the color code
    pub color: u32,
    /// an unexplained word
    pub reserved: u32,
    /// the base width
    pub width: f32,
    /// the unexplained word version 5 added
    pub reserved_v5: u32,
    /// the points
    pub points: Vec<FfiFloatPoint>,
}

/// `page` as a record
pub(crate) fn legacy(page: &LegacyPage) -> Option<FfiLegacyPage> {
    let version = match page.version {
        LegacyVersion::V3 => FfiLegacyVersion::V3,
        LegacyVersion::V5 => FfiLegacyVersion::V5,
        _ => return None,
    };
    Some(FfiLegacyPage {
        header: page.header.to_vec(),
        version,
        layers: page
            .layers
            .iter()
            .map(|layer| FfiLegacyLayer {
                strokes: layer
                    .strokes
                    .iter()
                    .map(|stroke| FfiLegacyStroke {
                        pen: stroke.pen.code(),
                        color: stroke.color.code(),
                        reserved: stroke.reserved,
                        width: stroke.width,
                        reserved_v5: stroke.reserved_v5,
                        points: stroke.points.iter().map(Into::into).collect(),
                    })
                    .collect(),
            })
            .collect(),
        trailing: page.trailing.clone(),
    })
}

/// the header the tablet writes for a page of `version`
#[uniffi::export]
#[must_use]
pub fn legacy_header(version: FfiLegacyVersion) -> Vec<u8> {
    LegacyPage::new(version.into(), Vec::new()).header.to_vec()
}

/// a version 3 or 5 page as bytes
///
/// # Errors
/// `Invalid` if the header is not 43 bytes.
#[uniffi::export]
pub fn legacy_write(page: FfiLegacyPage) -> Result<Vec<u8>, FfiBlocksError> {
    let layers = page
        .layers
        .into_iter()
        .map(|layer| {
            LegacyLayer::new(
                layer
                    .strokes
                    .into_iter()
                    .map(|stroke| {
                        let mut made = LegacyStroke::new(
                            Pen::from_code(stroke.pen),
                            Color::from_code(stroke.color),
                            stroke.width,
                            stroke.points.into_iter().map(Into::into).collect(),
                        );
                        made.reserved = stroke.reserved;
                        made.reserved_v5 = stroke.reserved_v5;
                        made
                    })
                    .collect(),
            )
        })
        .collect();
    let mut made = LegacyPage::new(page.version.into(), layers);
    made.header = page
        .header
        .try_into()
        .map_err(|_| FfiBlocksError::Invalid {
            description: "a header is 43 bytes".to_owned(),
        })?;
    made.trailing = page.trailing;
    Ok(made.to_bytes())
}

#[cfg(test)]
mod tests {
    use super::{blocks_read, blocks_write, held};
    use rmapi::files::page::blocks::BlocksPage;

    #[test]
    fn every_committed_page_crosses_and_writes_back_as_it_was() {
        let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../testdata/rm");
        let mut read = 0;
        for entry in std::fs::read_dir(dir).unwrap() {
            let bytes = std::fs::read(entry.unwrap().path()).unwrap();
            if let Ok(page) = blocks_read(bytes.clone()) {
                assert_eq!(blocks_write(page).unwrap(), bytes);
                assert_eq!(
                    blocks_write(held(BlocksPage::read(&bytes).unwrap())).unwrap(),
                    bytes
                );
                read += 1;
            }
        }
        assert!(read > 20, "{read} pages");
    }
}
