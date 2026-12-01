@file:Suppress("TooManyFunctions")

package cc.hafa.rmapikt.files.page.blocks

import cc.hafa.rmapikt.ffi.FfiAnchor
import cc.hafa.rmapikt.ffi.FfiAuthorId
import cc.hafa.rmapikt.ffi.FfiBlock
import cc.hafa.rmapikt.ffi.FfiBlockBody
import cc.hafa.rmapikt.ffi.FfiBlockStroke
import cc.hafa.rmapikt.ffi.FfiCrdtId
import cc.hafa.rmapikt.ffi.FfiFloatPoint
import cc.hafa.rmapikt.ffi.FfiGroupItem
import cc.hafa.rmapikt.ffi.FfiHighlightItem
import cc.hafa.rmapikt.ffi.FfiLwwBool
import cc.hafa.rmapikt.ffi.FfiLwwByte
import cc.hafa.rmapikt.ffi.FfiLwwFloat
import cc.hafa.rmapikt.ffi.FfiLwwId
import cc.hafa.rmapikt.ffi.FfiLwwRectangle
import cc.hafa.rmapikt.ffi.FfiLwwSize
import cc.hafa.rmapikt.ffi.FfiLwwString
import cc.hafa.rmapikt.ffi.FfiLwwStyle
import cc.hafa.rmapikt.ffi.FfiMigrationInfo
import cc.hafa.rmapikt.ffi.FfiNodeItem
import cc.hafa.rmapikt.ffi.FfiPackedPoint
import cc.hafa.rmapikt.ffi.FfiPageInfo
import cc.hafa.rmapikt.ffi.FfiPaperSize
import cc.hafa.rmapikt.ffi.FfiPoints
import cc.hafa.rmapikt.ffi.FfiRectangle
import cc.hafa.rmapikt.ffi.FfiRootText
import cc.hafa.rmapikt.ffi.FfiScene
import cc.hafa.rmapikt.ffi.FfiSceneInfo
import cc.hafa.rmapikt.ffi.FfiSceneTree
import cc.hafa.rmapikt.ffi.FfiSize
import cc.hafa.rmapikt.ffi.FfiStrokeItem
import cc.hafa.rmapikt.ffi.FfiStyleValue
import cc.hafa.rmapikt.ffi.FfiTextRun
import cc.hafa.rmapikt.ffi.FfiTextRunItem
import cc.hafa.rmapikt.ffi.FfiTextStyle
import cc.hafa.rmapikt.ffi.FfiTreeNode
import cc.hafa.rmapikt.ffi.FfiUnparsed
import cc.hafa.rmapikt.ffi.FfiUnparsedItem
import cc.hafa.rmapikt.ffi.FfiUnparsedSceneItem
import cc.hafa.rmapikt.ffi.FfiWireHighlight
import cc.hafa.rmapikt.ffi.FfiWireString
import cc.hafa.rmapikt.files.page.Color
import cc.hafa.rmapikt.files.page.CrdtId
import cc.hafa.rmapikt.files.page.InlineFormat
import cc.hafa.rmapikt.files.page.PaperSize
import cc.hafa.rmapikt.files.page.ParagraphStyle
import cc.hafa.rmapikt.files.page.Pen
import cc.hafa.rmapikt.files.page.Rectangle
import cc.hafa.rmapikt.files.page.public
import okio.ByteString.Companion.toByteString

internal fun CrdtId.ffi(): FfiCrdtId = FfiCrdtId(author.toUByte(), counter)

private fun FfiWireString.public(): WireString = WireString(text, isAscii.toInt())

private fun WireString.ffi(): FfiWireString = FfiWireString(text, isAscii.toUByte())

private fun FfiRectangle.public(): Rectangle = Rectangle(x, y, width, height)

private fun Rectangle.ffi(): FfiRectangle = FfiRectangle(x, y, width, height)

private fun FfiPaperSize.public(): PaperSize = PaperSize(width.toLong(), height.toLong())

private fun PaperSize.ffi(): FfiPaperSize = FfiPaperSize(width.toUInt(), height.toUInt())

private fun FfiSize.public(): Size = Size(width, height)

private fun Size.ffi(): FfiSize = FfiSize(width, height)

private fun FfiLwwString.public() = LwwValue(timestamp.public(), value.public())

private fun FfiLwwBool.public() = LwwValue(timestamp.public(), value)

private fun FfiLwwId.public() = LwwValue(timestamp.public(), value.public())

private fun FfiLwwByte.public() = LwwValue(timestamp.public(), value.toInt())

private fun FfiLwwFloat.public() = LwwValue(timestamp.public(), value)

private fun FfiLwwRectangle.public() = LwwValue(timestamp.public(), value.public())

private fun FfiLwwSize.public() = LwwValue(timestamp.public(), value.public())

private fun FfiLwwStyle.public() =
    LwwValue(timestamp.public(), StyleValue(value.marker.toInt(), ParagraphStyle(value.style.toInt())))

@JvmName("stringFfi")
private fun LwwValue<WireString>.ffi() = FfiLwwString(timestamp.ffi(), value.ffi())

@JvmName("boolFfi")
private fun LwwValue<Boolean>.ffi() = FfiLwwBool(timestamp.ffi(), value)

@JvmName("idFfi")
private fun LwwValue<CrdtId>.ffi() = FfiLwwId(timestamp.ffi(), value.ffi())

@JvmName("byteFfi")
private fun LwwValue<Int>.ffi() = FfiLwwByte(timestamp.ffi(), value.toUByte())

@JvmName("floatFfi")
private fun LwwValue<Float>.ffi() = FfiLwwFloat(timestamp.ffi(), value)

@JvmName("rectangleFfi")
private fun LwwValue<Rectangle>.ffi() = FfiLwwRectangle(timestamp.ffi(), value.ffi())

@JvmName("sizeFfi")
private fun LwwValue<Size>.ffi() = FfiLwwSize(timestamp.ffi(), value.ffi())

@JvmName("styleFfi")
private fun LwwValue<StyleValue>.ffi() =
    FfiLwwStyle(timestamp.ffi(), FfiStyleValue(value.marker.toUByte(), value.style.code.toUByte()))

private fun FfiUnparsedItem.public(): UnparsedItem = UnparsedItem(itemType.toInt(), data.toByteString())

private fun UnparsedItem.ffi(): FfiUnparsedItem = FfiUnparsedItem(itemType.toUByte(), data.toByteArray())

private fun FfiWireHighlight.public(): WireHighlight = WireHighlight(
    Color(color.toInt()),
    text.public(),
    rectangles.map { it.public() },
    start?.toLong(),
    length?.toLong(),
    colorRgba?.toInt(),
)

private fun WireHighlight.ffi(): FfiWireHighlight = FfiWireHighlight(
    start?.toUInt(),
    length?.toUInt(),
    color.code.toUInt(),
    text.ffi(),
    rectangles.map { it.ffi() },
    colorRgba?.toUInt(),
)

internal fun FfiBlockStroke.public(): Stroke = Stroke(
    pen = Pen(pen.toInt()),
    color = Color(color.toInt()),
    points = when (val points = points) {
        is FfiPoints.Float -> Points.Float(points.points.map { it.public() })
        is FfiPoints.Packed -> Points.Packed(
            points.points.map {
                PackedPoint(it.x, it.y, it.speed.toInt(), it.width.toInt(), it.direction.toInt(), it.pressure.toInt())
            },
        )
    },
    thicknessScale = thicknessScale,
    startingLength = startingLength,
    timestampId = timestampId?.public(),
    moveId = moveId?.public(),
    colorRgba = colorRgba?.toInt(),
)

private fun Stroke.ffi(): FfiBlockStroke = FfiBlockStroke(
    pen.code.toUInt(),
    color.code.toUInt(),
    thicknessScale,
    startingLength,
    when (points) {
        is Points.Float -> FfiPoints.Float(points.points.map { it.ffi() })
        is Points.Packed -> FfiPoints.Packed(
            points.points.map {
                FfiPackedPoint(
                    it.x,
                    it.y,
                    it.speed.toUShort(),
                    it.width.toUShort(),
                    it.direction.toUByte(),
                    it.pressure.toUByte(),
                )
            },
        )
    },
    timestampId?.ffi(),
    moveId?.ffi(),
    colorRgba?.toUInt(),
)

internal fun FfiFloatPoint.public(): FloatPoint = FloatPoint(x, y, speed, direction, width, pressure)

internal fun FloatPoint.ffi(): FfiFloatPoint = FfiFloatPoint(x, y, speed, direction, width, pressure)

private fun <V> element(itemId: FfiCrdtId, leftId: FfiCrdtId, rightId: FfiCrdtId, deletedLength: UInt, value: V?) =
    SequenceItem(itemId.public(), leftId.public(), rightId.public(), deletedLength.toLong(), value)

private fun FfiHighlightItem.public() =
    SceneItem(parentId.public(), element(itemId, leftId, rightId, deletedLength, value?.public()))

private fun FfiGroupItem.public() =
    SceneItem(parentId.public(), element(itemId, leftId, rightId, deletedLength, value?.public()))

private fun FfiStrokeItem.public() =
    SceneItem(parentId.public(), element(itemId, leftId, rightId, deletedLength, value?.public()))

private fun FfiUnparsedSceneItem.public() =
    SceneItem(parentId.public(), element(itemId, leftId, rightId, deletedLength, value?.public()))

@JvmName("highlightFfi")
private fun SceneItem<WireHighlight>.ffi() = FfiHighlightItem(
    parentId.ffi(),
    item.itemId.ffi(),
    item.leftId.ffi(),
    item.rightId.ffi(),
    item.deletedLength.toUInt(),
    item.value?.ffi(),
)

@JvmName("groupFfi")
private fun SceneItem<CrdtId>.ffi() = FfiGroupItem(
    parentId.ffi(),
    item.itemId.ffi(),
    item.leftId.ffi(),
    item.rightId.ffi(),
    item.deletedLength.toUInt(),
    item.value?.ffi(),
)

@JvmName("strokeFfi")
private fun SceneItem<Stroke>.ffi() = FfiStrokeItem(
    parentId.ffi(),
    item.itemId.ffi(),
    item.leftId.ffi(),
    item.rightId.ffi(),
    item.deletedLength.toUInt(),
    item.value?.ffi(),
)

@JvmName("unparsedFfi")
private fun SceneItem<UnparsedItem>.ffi() = FfiUnparsedSceneItem(
    parentId.ffi(),
    item.itemId.ffi(),
    item.leftId.ffi(),
    item.rightId.ffi(),
    item.deletedLength.toUInt(),
    item.value?.ffi(),
)

private fun FfiRootText.public() = RootText(
    blockId.public(),
    items.map {
        SequenceItem(
            it.itemId.public(),
            it.leftId.public(),
            it.rightId.public(),
            it.deletedLength.toLong(),
            it.value?.let { run -> TextRun(run.text.public(), run.format?.toLong()) },
        )
    },
    styles.map { TextStyle(it.charId.public(), it.style.public()) },
    posX,
    posY,
    width,
    stampedWidth?.public(),
)

private fun RootText.ffi() = FfiRootText(
    blockId.ffi(),
    items.map {
        FfiTextRunItem(
            it.itemId.ffi(),
            it.leftId.ffi(),
            it.rightId.ffi(),
            it.deletedLength.toUInt(),
            it.value?.let { run -> FfiTextRun(run.text.ffi(), run.format?.toUInt()) },
        )
    },
    styles.map { FfiTextStyle(it.charId.ffi(), it.style.ffi()) },
    posX,
    posY,
    width,
    stampedWidth?.ffi(),
)

private fun FfiSceneInfo.public() = SceneInfo(
    currentLayer.public(),
    backgroundVisible?.public(),
    rootDocumentVisible?.public(),
    paperSize?.public(),
    unidentifiedRectangle?.public(),
    paperSizeF64?.public(),
    stampedPaperSize?.public(),
    textWidthSetting?.public(),
)

private fun SceneInfo.ffi() = FfiSceneInfo(
    currentLayer.ffi(),
    backgroundVisible?.ffi(),
    rootDocumentVisible?.ffi(),
    paperSize?.ffi(),
    unidentifiedRectangle?.ffi(),
    paperSizeF64?.ffi(),
    stampedPaperSize?.ffi(),
    textWidthSetting?.ffi(),
)

@Suppress("CyclomaticComplexMethod")
internal fun FfiBlock.public(): Block = Block(
    reserved.toInt(),
    minVersion.toInt(),
    currentVersion.toInt(),
    when (val body = body) {
        is FfiBlockBody.MigrationInfo ->
            body.value.let { MigrationInfo(it.migrationId.public(), it.isDevice, it.unknownFlag) }
        is FfiBlockBody.SceneTree ->
            body.value.let { SceneTree(it.treeId.public(), it.nodeId.public(), it.isUpdate, it.parentId.public()) }
        is FfiBlockBody.TreeNode -> body.value.let { node ->
            TreeNode(
                node.nodeId.public(),
                node.label.public(),
                node.visible.public(),
                node.anchor?.let {
                    Anchor(it.id.public(), it.kind.public(), it.threshold.public(), it.originX.public())
                },
            )
        }
        is FfiBlockBody.Highlight -> BlockBody.Highlight(body.value.public())
        is FfiBlockBody.Group -> BlockBody.Group(body.value.public())
        is FfiBlockBody.Stroke -> BlockBody.Stroke(body.value.public())
        is FfiBlockBody.Text -> BlockBody.Text(body.value.public())
        is FfiBlockBody.RootText -> body.value.public()
        is FfiBlockBody.Tombstone -> BlockBody.Tombstone(body.value.public())
        is FfiBlockBody.AuthorIds ->
            BlockBody.AuthorIds(body.value.map { AuthorId(it.uuid.toByteString(), it.author.toInt()) })
        is FfiBlockBody.PageInfo -> body.value.let {
            PageInfo(
                it.loadsCount.toLong(),
                it.mergesCount.toLong(),
                it.textCharsCount.toLong(),
                it.textLinesCount.toLong(),
                it.typeFolioUseCount?.toLong(),
            )
        }
        is FfiBlockBody.SceneInfo -> body.value.public()
        is FfiBlockBody.Unparsed ->
            body.value.let { Unparsed(it.blockType.toInt(), it.data.toByteString(), it.declaredLength?.toLong()) }
    },
    tail.toByteString(),
)

@Suppress("CyclomaticComplexMethod")
internal fun Block.ffi(): FfiBlock = FfiBlock(
    reserved.toUByte(),
    minVersion.toUByte(),
    currentVersion.toUByte(),
    when (body) {
        is MigrationInfo -> FfiBlockBody.MigrationInfo(
            FfiMigrationInfo(body.migrationId.ffi(), body.isDevice, body.unknownFlag),
        )
        is SceneTree -> FfiBlockBody.SceneTree(
            FfiSceneTree(body.treeId.ffi(), body.nodeId.ffi(), body.isUpdate, body.parentId.ffi()),
        )
        is TreeNode -> FfiBlockBody.TreeNode(
            FfiTreeNode(
                body.nodeId.ffi(),
                body.label.ffi(),
                body.visible.ffi(),
                body.anchor?.let { FfiAnchor(it.id.ffi(), it.kind.ffi(), it.threshold.ffi(), it.originX.ffi()) },
            ),
        )
        is BlockBody.Highlight -> FfiBlockBody.Highlight(body.item.ffi())
        is BlockBody.Group -> FfiBlockBody.Group(body.item.ffi())
        is BlockBody.Stroke -> FfiBlockBody.Stroke(body.item.ffi())
        is BlockBody.Text -> FfiBlockBody.Text(body.item.ffi())
        is RootText -> FfiBlockBody.RootText(body.ffi())
        is BlockBody.Tombstone -> FfiBlockBody.Tombstone(body.item.ffi())
        is BlockBody.AuthorIds ->
            FfiBlockBody.AuthorIds(body.rows.map { FfiAuthorId(it.uuid.toByteArray(), it.author.toUShort()) })
        is PageInfo -> FfiBlockBody.PageInfo(
            FfiPageInfo(
                body.loadsCount.toUInt(),
                body.mergesCount.toUInt(),
                body.textCharsCount.toUInt(),
                body.textLinesCount.toUInt(),
                body.typeFolioUseCount?.toUInt(),
            ),
        )
        is SceneInfo -> FfiBlockBody.SceneInfo(body.ffi())
        is Unparsed ->
            FfiBlockBody.Unparsed(
                FfiUnparsed(body.blockType.toUByte(), body.data.toByteArray(), body.declaredLength?.toUInt()),
            )
    },
    tail.toByteArray(),
)

internal fun FfiScene.public(): Scene {
    fun node(index: Int): SceneNode = nodes[index].let { node ->
        SceneNode(
            node.id.public(),
            node.label,
            node.visible,
            node.items.map { item ->
                when (item) {
                    is FfiNodeItem.Node -> NodeItem.Node(node(item.index.toInt()))
                    is FfiNodeItem.Stroke -> NodeItem.Stroke(item.id.public(), item.stroke.public())
                    is FfiNodeItem.Highlight -> NodeItem.Highlight(item.id.public(), item.highlight.public())
                    is FfiNodeItem.Text -> NodeItem.Text(item.id.public(), item.value.public())
                }
            },
        )
    }
    return Scene(
        node(0),
        text?.let { text ->
            SceneText(
                text.paragraphs.map { paragraph ->
                    Paragraph(
                        paragraph.start.public(),
                        paragraph.text,
                        paragraph.formats.map { ParagraphFormat(it.before.toInt(), InlineFormat(it.code.toInt())) },
                        paragraph.style?.let { ParagraphStyle(it.toInt()) },
                    )
                },
                text.x,
                text.y,
                text.width,
            )
        },
        currentLayer?.public(),
        backgroundVisible,
        rootDocumentVisible,
        paperSize?.public(),
    )
}
