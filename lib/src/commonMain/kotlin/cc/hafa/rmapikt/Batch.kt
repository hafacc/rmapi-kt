package cc.hafa.rmapikt

import cc.hafa.rmapikt.files.FileName

/**
 * Files of any items, read through one [Client], to push or pull together; [Client.batch]
 * starts an empty one.
 *
 * [add] and [extend] take any [ClientFile] of the client. [push] writes the edits of every
 * file in one root write, all or none, so a new page goes up with the `.content` that lists
 * it, and [pull] merges each onto the account's copy from one read of the root. [add] refuses
 * a file read through another client, or a second copy of a file the batch holds, at once.
 * [Client.pushAll] and [Client.pullAll] are shorthand for a batch of a list.
 * A batch is pushed or pulled once; a later add, push or pull throws [IllegalStateException].
 *
 * ```
 * val content = client.content(document)
 * val id = content.addPage(PagePosition.END)
 * client.blankPage(document, id, DeviceModel.RM110).use { page ->
 *     client.batch().add(content).add(page).push(OnConflict.MERGE)
 * }
 * ```
 */
public class Batch internal constructor(private val client: Client) {
    private class Entry(val file: ClientFile<*>, val id: ItemId, val name: FileName)

    private val entries: MutableList<Entry> = mutableListOf()

    private var spent = false

    /**
     * Adds [file], returning this.
     *
     * @throws AddException [AddException.OtherClient] if [file] was read through another
     *   client, and [AddException.FileTwice] if the batch holds a copy of it; the batch is then
     *   as it was
     * @throws IllegalStateException if [file] is no longer held with its client
     */
    public fun add(file: ClientFile<*>): Batch = apply {
        unspent()
        entries += entry(file, entries)
    }

    /**
     * Adds every one of [files], returning this.
     *
     * @throws AddException as [add] does, for the first file refused; the batch is then as it
     *   was before the call
     * @throws IllegalStateException if one of [files] is no longer held with its client
     */
    public fun extend(files: Iterable<ClientFile<*>>): Batch = apply {
        unspent()
        val added = mutableListOf<Entry>()
        for (file in files) added += entry(file, entries + added)
        entries += added
    }

    /**
     * Writes the edits of every file in one root write, as each one's [ClientFile.push] does; a
     * page may be one a `.content` in the batch adds, and a file with no edits is not checked.
     *
     * @throws PushException as [ClientFile.push] does, with the first file whose copy changed;
     *   a failed push writes nothing and leaves every file and its `item` as they were
     * @throws IllegalStateException if a push, pull or put of one of the files is running, one
     *   is no longer held with its client, or the batch was pushed or pulled before, and after
     *   the client's library signs out, unless no file has edits, when the push succeeds and
     *   sends nothing
     */
    public suspend fun push(onConflict: OnConflict = OnConflict.FAIL): Unit {
        spend()
        val files = entries.map { it.file.ffi() }
        client.pushed { rust { client.ffi.pushAll(files, onConflict.ffi()) } }.ran()
    }

    /**
     * Reads the account's copy of every file from one read of the root and merges each one's
     * edits onto it, as each one's [ClientFile.pull] does; nothing is written.
     *
     * @throws PullException as [ClientFile.pull] does; a failed pull leaves every file and its
     *   `item` as they were
     * @throws IllegalStateException as [push] does
     */
    public suspend fun pull() {
        spend()
        rust { client.handle.pullAll(entries.map { it.file.ffi() }) }.ran()
    }

    override fun toString(): String = "Batch(${entries.map { it.file }})"

    private fun unspent() = check(!spent) { "a batch is pushed or pulled once" }

    private fun spend() {
        unspent()
        spent = true
    }

    private fun entry(file: ClientFile<*>, held: List<Entry>): Entry {
        if (file.client !== client) throw AddException.OtherClient("the file was read through another client")
        val entry = Entry(file, file.item.id, file.fileName)
        if (held.any { it.file === file || (it.id == entry.id && it.name == entry.name) }) {
            val spelled = entry.name.spelled(entry.id)
            throw AddException.FileTwice(entry.id, entry.name, "the file $spelled is listed twice")
        }
        return entry
    }
}
