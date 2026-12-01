package cc.hafa.rmapikt.files.page.blocks

import cc.hafa.rmapikt.files.page.CrdtId
import cc.hafa.rmapikt.files.page.PaperSize

/** A page's resolved contents, the core's `Scene`. */
public data class Scene(
    /** The scene tree's root node, whose items are the page's layers. */
    val root: SceneNode,
    /** The typed text, if any. */
    val text: SceneText?,
    /** The selected layer, if set. */
    val currentLayer: CrdtId?,
    /** Whether the template is shown, if set. */
    val backgroundVisible: Boolean?,
    /** Whether the underlying document is shown, if set. */
    val rootDocumentVisible: Boolean?,
    /** The page size in device pixels, if set. */
    val paperSize: PaperSize?,
) {
    /** The page's layers, in order. */
    public fun layers(): List<SceneNode> = root.items.mapNotNull { (it as? NodeItem.Node)?.node }

    /** Every stroke in drawing order with its item's id, including those in nested layers. */
    public fun strokes(): List<Pair<CrdtId, Stroke>> = buildList {
        val open = ArrayDeque(listOf(root.items.iterator()))
        while (open.isNotEmpty()) {
            val items = open.last()
            if (!items.hasNext()) {
                open.removeLast()
            } else {
                when (val item = items.next()) {
                    is NodeItem.Node -> open.addLast(item.node.items.iterator())
                    is NodeItem.Stroke -> add(item.id to item.stroke)
                    is NodeItem.Highlight, is NodeItem.Text -> Unit
                }
            }
        }
    }
}

/** A node of the scene tree, either a layer or a group within one. */
public data class SceneNode(
    /** The node's id. */
    val id: CrdtId,
    /** The name, if set. */
    val label: String?,
    /** Whether it is shown, if set. */
    val visible: Boolean?,
    /** The items it holds, in order. */
    val items: List<NodeItem>,
)

/** An item in a node. */
public sealed interface NodeItem {
    /** A nested [node]. */
    public data class Node(
        /** The node. */
        val node: SceneNode,
    ) : NodeItem

    /** A stroke. */
    public data class Stroke(
        /** The item's id. */
        val id: CrdtId,
        /** The stroke. */
        val stroke: cc.hafa.rmapikt.files.page.blocks.Stroke,
    ) : NodeItem

    /** A highlight. */
    public data class Highlight(
        /** The item's id. */
        val id: CrdtId,
        /** The highlight. */
        val highlight: WireHighlight,
    ) : NodeItem

    /** A text item with an undecoded value. */
    public data class Text(
        /** The item's id. */
        val id: CrdtId,
        /** The value. */
        val value: UnparsedItem,
    ) : NodeItem
}

/** A page's typed text. */
public data class SceneText(
    /** The paragraphs, in order. */
    val paragraphs: List<Paragraph>,
    /** The text box's left edge. */
    val x: Double,
    /** The text box's top edge. */
    val y: Double,
    /** The text box's width. */
    val width: Float,
)

/** A paragraph of typed text. */
public data class Paragraph(
    /** The newline that starts it, or [END] for the first paragraph. */
    val start: CrdtId,
    /** Its text, without the newline. */
    val text: String,
    /** Inline format codes, each with the number of characters of [text] before it. */
    val formats: List<ParagraphFormat>,
    /** Its style, if set. */
    val style: cc.hafa.rmapikt.files.page.ParagraphStyle?,
)

/** An inline format code of a paragraph, after [before] of its characters. */
public data class ParagraphFormat(
    /** The number of characters before it. */
    val before: Int,
    /** The code. */
    val code: cc.hafa.rmapikt.files.page.InlineFormat,
)
