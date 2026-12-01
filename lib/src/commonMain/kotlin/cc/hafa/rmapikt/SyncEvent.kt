package cc.hafa.rmapikt

import cc.hafa.rmapikt.files.objectOf
import cc.hafa.rmapikt.files.wireJson
import cc.hafa.rmapikt.files.without
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject

/** The kind of a sync notification. */
@Serializable
public enum class SyncEventKind {
    /** A device finished syncing, written `SyncComplete`. */
    @SerialName("SyncComplete")
    SYNC_COMPLETE,
}

/** What a sync notification says about the sync. */
@Serializable
public data class SyncEventAttributes(
    /** The kind of event. */
    public val event: SyncEventKind,
    /** The device that synced: a tablet's serial, or the id a client registered with. */
    @SerialName("sourceDeviceID")
    public val sourceDeviceId: DeviceId,
    /** The account that synced, as an auth0 id. */
    @SerialName("auth0UserID")
    public val auth0UserId: String,
    /** The user id, the same as [auth0UserId] in every event seen. */
    @SerialName("userID")
    public val userId: String? = null,
    /** The family the event belongs to. */
    public val eventType: String? = null,
    /** The version of the event's format. */
    public val eventVersion: String? = null,
    /** The organization of a managed account, otherwise empty. */
    @SerialName("orgID")
    public val orgId: String? = null,
    /** Every other attribute. */
    @Transient
    public val extra: JsonObject = JsonObject(emptyMap()),
)

/** The notice that a device finished syncing, from [Client.notifications]. */
@Serializable
public data class SyncEvent(
    /** What it says about the sync. */
    public val attributes: SyncEventAttributes,
    /** The notification's id, if the server sent one. */
    @SerialName("messageid")
    public val messageId: String? = null,
    /** Every other field. */
    @Transient
    public val extra: JsonObject = JsonObject(emptyMap()),
) {
    /** Whether [device] synced, as a client's own writes show. */
    public fun isFrom(device: DeviceId): Boolean = attributes.sourceDeviceId == device
}

/** What [Client.notifications] gives. */
public sealed interface Notification {
    /** A device finished syncing, as [event] says. */
    public data class Synced(public val event: SyncEvent) : Notification

    /**
     * The socket opened again after the last one ended, so a sync in between may have been
     * missed; read the account again.
     */
    public data object Reconnected : Notification
}

/** the event the core's JSON [text] spells, with the keys no field reads kept in each `extra` */
internal fun syncEventOf(text: String): SyncEvent {
    val event = wireJson.decodeFromString(SyncEvent.serializer(), text)
    val whole = objectOf(text)
    val attributes = whole["attributes"] as? JsonObject ?: JsonObject(emptyMap())
    return event.copy(
        attributes = event.attributes.copy(
            extra = attributes.without(
                "event",
                "sourceDeviceID",
                "auth0UserID",
                "userID",
                "eventType",
                "eventVersion",
                "orgID",
            ),
        ),
        extra = whole.without("attributes", "messageid"),
    )
}
