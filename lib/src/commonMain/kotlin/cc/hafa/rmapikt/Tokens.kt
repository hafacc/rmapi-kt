package cc.hafa.rmapikt

import cc.hafa.rmapikt.ffi.FfiDeviceDescription
import cc.hafa.rmapikt.ffi.checkConnectCode
import cc.hafa.rmapikt.ffi.deviceAccount
import cc.hafa.rmapikt.ffi.deviceTokenDevice
import cc.hafa.rmapikt.ffi.fetchSession
import cc.hafa.rmapikt.ffi.parseDeviceToken
import cc.hafa.rmapikt.ffi.parseSessionToken
import cc.hafa.rmapikt.ffi.register as registerDevice
import cc.hafa.rmapikt.ffi.sessionDevice
import cc.hafa.rmapikt.platform.OkHttpPlatform
import cc.hafa.rmapikt.platform.Platform
import cc.hafa.rmapikt.platform.PlatformAdapter

/**
 * The long-lived token a registered device keeps, which a [Client] trades for a session.
 *
 * Its text is a secret: [toString] does not show it.
 */
public class DeviceToken internal constructor(internal val value: String) {
    /** The account the token's device is registered to. */
    public val account: AccountId get() = deviceAccount(this)

    /** The id the token's device registered under. */
    public val device: DeviceId get() = deviceTokenDevice(this)

    /** The token's text, to save and parse again later. */
    public fun reveal(): String = value

    override fun equals(other: Any?): Boolean = other is DeviceToken && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = "DeviceToken(…)"

    /** Parsing a device token, and registering a device for one. */
    public companion object {
        /** Parses a JWT that names a device and an account, throwing [TokenException] for other text. */
        public fun parse(text: String): DeviceToken = rust { parseDeviceToken(text) }

        /**
         * Registers a new device with [code], a one-time code from the account's settings, as
         * [description], under [deviceId] or a new random id when null.
         */
        public suspend fun register(
            code: ConnectCode,
            description: DeviceDescription,
            deviceId: DeviceId? = null,
            platform: Platform = OkHttpPlatform(),
            options: ClientOptions = ClientOptions(),
        ): DeviceToken = rust {
            registerDevice(PlatformAdapter(platform), code.value, options.ffi(), description.ffi(), deviceId)
        }
    }
}

/**
 * The short-lived token that authorizes requests, which names the device it was issued to.
 *
 * Its text is a secret: [toString] does not show it.
 */
public class SessionToken internal constructor(internal val value: String) {
    /** The device the token was issued to. */
    public val device: DeviceId get() = sessionDevice(this)

    /** The token's text, to save and parse again later. */
    public fun reveal(): String = value

    override fun equals(other: Any?): Boolean = other is SessionToken && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = "SessionToken(…)"

    /** Parsing a session token, and fetching one. */
    public companion object {
        /** Parses a JWT that names a device, throwing [TokenException] for other text. */
        public fun parse(text: String): SessionToken = rust { parseSessionToken(text) }

        /** Trades [device] for a new session. */
        public suspend fun fetch(
            device: DeviceToken,
            platform: Platform = OkHttpPlatform(),
            options: ClientOptions = ClientOptions(),
        ): SessionToken = rust { fetchSession(PlatformAdapter(platform), device, options.ffi()) }
    }
}

/** A one-time code from the account's settings that registers a new device. */
@JvmInline
public value class ConnectCode private constructor(public val value: String) {
    override fun toString(): String = value

    /** Parsing a connect code. */
    public companion object {
        /** Checks that [text] is eight characters, throwing [ConnectCodeException] for other text. */
        public fun parse(text: String): ConnectCode = rust {
            checkConnectCode(text)
            ConnectCode(text)
        }
    }
}

/** What kind of device a registration says it is, which the account shows in its device list. */
public enum class DeviceDescription {
    /** A Windows desktop app. */
    DESKTOP_WINDOWS,

    /** A macOS desktop app. */
    DESKTOP_MACOS,

    /** A Linux desktop app. */
    DESKTOP_LINUX,

    /** An Android app. */
    MOBILE_ANDROID,

    /** An iOS app. */
    MOBILE_IOS,

    /** The Chrome extension. */
    BROWSER_CHROME,

    /** A tablet. */
    REMARKABLE,
    ;

    internal fun ffi(): FfiDeviceDescription = when (this) {
        DESKTOP_WINDOWS -> FfiDeviceDescription.DESKTOP_WINDOWS
        DESKTOP_MACOS -> FfiDeviceDescription.DESKTOP_MACOS
        DESKTOP_LINUX -> FfiDeviceDescription.DESKTOP_LINUX
        MOBILE_ANDROID -> FfiDeviceDescription.MOBILE_ANDROID
        MOBILE_IOS -> FfiDeviceDescription.MOBILE_IOS
        BROWSER_CHROME -> FfiDeviceDescription.BROWSER_CHROME
        REMARKABLE -> FfiDeviceDescription.REMARKABLE
    }
}
