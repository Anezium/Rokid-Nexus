package com.anezium.rokidbus.shared

import java.util.UUID

object BusConstants {
    const val SERVICE_NAME = "RokidBus"
    const val AUDIO_SERVICE_NAME = "RokidBusAudio"
    const val AUDIO_SPP_UUID_STRING = "3fd6b1e2-9a47-4c0b-8e5d-71c2a9f0b4d8"
    val AUDIO_SPP_UUID: UUID = UUID.fromString(AUDIO_SPP_UUID_STRING)
    const val SPP_UUID_STRING = "0b005957-ec6d-4af5-bcba-6c786c46634e"
    const val CXR_KEY = "rokidbus"
    const val ACTION_HUB = "com.anezium.rokidbus.action.HUB"
    const val ACTION_CLIENT = "com.anezium.rokidbus.action.CLIENT"
    const val ACTION_PLUGIN = "com.anezium.rokidbus.action.PLUGIN"
    const val META_DATA_PATHS = "com.anezium.rokidbus.paths"
    const val META_PLUGIN_ID = "com.anezium.rokidbus.plugin.ID"
    const val META_PLUGIN_DISPLAY_NAME = "com.anezium.rokidbus.plugin.DISPLAY_NAME"
    const val META_PLUGIN_ICON = "com.anezium.rokidbus.plugin.ICON"
    const val META_PLUGIN_ICON_DRAWABLE = "com.anezium.rokidbus.plugin.ICON_DRAWABLE"

    /**
     * A string-array resource of `name|pathData` entries: the plugin's own HUD
     * glyphs, which the hub reads cross-package and forwards to the glasses.
     * See [GlyphContract].
     */
    const val META_PLUGIN_GLYPHS = "com.anezium.rokidbus.plugin.GLYPHS"
    const val META_PLUGIN_API_VERSION = "com.anezium.rokidbus.plugin.API_VERSION"
    const val META_PLUGIN_CAPABILITIES = "com.anezium.rokidbus.plugin.CAPABILITIES"
    const val META_PLUGIN_RECEIVE_PREFIXES = "com.anezium.rokidbus.plugin.RECEIVE_PREFIXES"
    const val META_PLUGIN_SETTINGS_ACTIVITY = "com.anezium.rokidbus.plugin.SETTINGS_ACTIVITY"
    const val META_PLUGIN_LAUNCHABLE = "com.anezium.rokidbus.plugin.LAUNCHABLE"
    const val META_PLUGIN_GUARDIAN_SERVICE = "com.anezium.rokidbus.plugin.GUARDIAN_SERVICE"

    /**
     * A raw JSON resource holding the plugin's skill catalog; declaring it requests the
     * `skills_provider` grant. Hubs that predate skills ignore the key, so the plugin still loads.
     * See [com.anezium.rokidbus.shared.skills.SkillCatalogParser].
     */
    const val META_PLUGIN_SKILLS = "com.anezium.rokidbus.plugin.SKILLS"

    /** `true` requests the `skills_client` grant, ignored by hubs that predate skills. */
    const val META_PLUGIN_SKILLS_CLIENT = "com.anezium.rokidbus.plugin.SKILLS_CLIENT"
    const val API_VERSION = 3
    const val CXR_CONTROL_MAX_BYTES = 3 * 1024
    val SPP_UUID: UUID = UUID.fromString(SPP_UUID_STRING)
}

object BusPaths {
    // Dedicated authenticated audio socket only; never dispatched through the bus.
    const val CORE_AUDIO_RELAY_PREFIX = "/core/audio-relay"
    const val CORE_AUDIO_RELAY_START = "$CORE_AUDIO_RELAY_PREFIX/start"
    const val CORE_AUDIO_RELAY_READY = "$CORE_AUDIO_RELAY_PREFIX/ready"
    const val CORE_AUDIO_RELAY_FRAME = "$CORE_AUDIO_RELAY_PREFIX/frame"
    const val CORE_AUDIO_RELAY_STATUS = "$CORE_AUDIO_RELAY_PREFIX/status"
    const val CORE_AUDIO_RELAY_KEEPALIVE = "$CORE_AUDIO_RELAY_PREFIX/keepalive"
    const val CORE_AUDIO_RELAY_STOP = "$CORE_AUDIO_RELAY_PREFIX/stop"
    const val CORE_AUDIO_RELAY_ERROR = "$CORE_AUDIO_RELAY_PREFIX/error"

    fun isAudioRelayPath(path: String): Boolean =
        path == CORE_AUDIO_RELAY_PREFIX || path.startsWith("$CORE_AUDIO_RELAY_PREFIX/")

    const val PROBE_ECHO = "/probe/echo"
    const val PROBE_HTTP = "/probe/http"
    const val PROBE_BIGDATA = "/probe/bigdata"
    const val PROBE_START_CLIENT = "/probe/start-client"
    const val PROBE_LAUNCH_ACTIVITY = "/probe/launch-activity"
    const val HTTP_REQUEST = "/http/request"
    const val HTTP_REPLY = "/http/request/reply"
    const val SURFACE_SHOW = "/surface/show"
    const val SURFACE_UPDATE = "/surface/update"
    const val SURFACE_HIDE = "/surface/hide"
    const val SURFACE_INPUT = "/surface/input"
    const val SURFACE_TEXT_COMMITTED = "/surface/text-committed"
    const val INK_SHOW = "/ink/show"
    const val INK_UPDATE = "/ink/update"
    const val INK_HIDE = "/ink/hide"
    const val INK_EVENT = "/ink/event"
    const val PIN_SHOW = "/pin/show"
    const val PIN_HIDE = "/pin/hide"
    const val NOTICE_SHOW = "/notice/show"
    const val NOTICE_UPDATE = "/notice/update"
    const val NOTICE_HIDE = "/notice/hide"
    const val NOTICE_INPUT = "/notice/input"
    const val NOTICE_ACTION = "/notice/action"
    const val NOTICE_CLOSED = "/notice/closed"
    const val ACTIVITY_START = "/activity/start"
    const val ACTIVITY_UPDATE = "/activity/update"
    const val ACTIVITY_END = "/activity/end"
    const val ACTIVITY_ACTION = "/activity/action"
    const val ACTIVITY_CLOSED = "/activity/closed"

    /**
     * Launcher bundle ([LauncherInteractiveContract]). Plugin to phone hub, owner-stamped like
     * `/activity/start`, `surfaces` grant: the outcome of one activity command, a route geometry
     * revision, and a compass heading. The phone forwards the last two to negotiated glasses.
     */
    const val ACTIVITY_RESULT = "/activity/result"
    const val ACTIVITY_GEOMETRY = "/activity/geometry"
    const val ACTIVITY_HEADING = "/activity/heading"

    /**
     * Launcher bundle. Plugin to phone hub, owner-stamped, `surfaces` grant: an event this plugin
     * announced with an `eventKey` is no longer on the phone. The phone forwards it to the glasses
     * with the owner it authenticated.
     */
    const val NOTICE_WITHDRAW = "/notice/withdraw"

    /** Launcher bundle, plugin to phone: forget every notification of the sender on the glasses. */
    const val NOTICE_FORGET = "/notice/forget"

    /**
     * Launcher bundle, phone to the plugin that sent `/notice/forget`: the phone hub holds the
     * request durably now, so the plugin may stop keeping it. Carries `forId`.
     */
    const val NOTICE_FORGET_ACCEPTED = "/notice/forget/accepted"
    // Reserved page v1 paths; no running hub dispatches them yet.
    const val PAGE_REQUEST = "/page/request"
    const val PAGE_RESPONSE = "/page/response"
    const val PAGE_ACTION = "/page/action"
    const val PAGE_RESULT = "/page/result"
    const val PAGE_VISIBILITY = "/page/visibility"
    const val PAGE_CLOSED = "/page/closed"
    const val TTS_SPEAK = "/tts/speak"
    const val TTS_STOP = "/tts/stop"

    /** Phone hub to glasses hub only; plugins cannot send or subscribe to this path. */
    const val TTS_CANCEL = "/tts/cancel"
    const val TTS_STARTED = "/tts/started"
    const val TTS_DONE = "/tts/done"
    const val LAUNCHER_LIST = "/launcher/list"
    const val LAUNCHER_GLYPHS = "/launcher/glyphs"
    const val LAUNCHER_OPEN = "/launcher/open"
    const val CAMERA_SESSION_STATE = "/camera/session/state"
    const val CAMERA_LINK_OFFER = "/camera/link/offer"
    const val CAMERA_FREEZE_RESULT = "/camera/freeze/result"
    const val CAMERA_FREEZE_IMAGE_CHUNK = "/camera/freeze/image/chunk"
    const val CAMERA_FREEZE_IMAGE_ACK = "/camera/freeze/image/ack"
    const val CAMERA_OVERLAY = "/camera/overlay"
    const val CAMERA_VISION_START = "/camera/vision/start"
    const val CAMERA_VISION_STOP = "/camera/vision/stop"
    const val CAMERA_VISION_FRAME = "/camera/vision/frame"
    const val CAMERA_VISION_STATE = "/camera/vision/state"
    const val CAMERA_SNAPSHOT_REQUEST = "/camera/snapshot/request"
    const val CAMERA_SNAPSHOT_RESULT = "/camera/snapshot/result"
    const val CAMERA_SNAPSHOT_ERROR = "/camera/snapshot/error"
    const val MEDIA_SYNC_STATUS = "/mediasync/status"
    const val MEDIA_SYNC_SETTINGS = "/mediasync/settings"
    const val MEDIA_SYNC_NOW = "/mediasync/now"
    const val MEDIA_SYNC_CONFIG = "/mediasync/config"
    const val MEDIA_SYNC_CONFIG_REQUEST = "/mediasync/config/request"
    const val MEDIA_SYNC_TRIGGER = "/mediasync/trigger"
    const val MEDIA_SYNC_STATE = "/mediasync/state"

    /** Data plane. Chunks ride here as binary envelopes over SPP; see MediaSyncTransferContract. */
    const val MEDIA_SYNC_XFER_PREFIX = "/mediasync/xfer"
    const val MEDIA_SYNC_XFER_CATALOG_REQUEST = "/mediasync/xfer/catalog/request"
    const val MEDIA_SYNC_XFER_CATALOG = "/mediasync/xfer/catalog"
    const val MEDIA_SYNC_XFER_FILE_REQUEST = "/mediasync/xfer/file/request"
    const val MEDIA_SYNC_XFER_FILE_BEGIN = "/mediasync/xfer/file/begin"
    const val MEDIA_SYNC_XFER_FILE_CHUNK = "/mediasync/xfer/file/chunk"
    const val MEDIA_SYNC_XFER_FILE_PROGRESS = "/mediasync/xfer/file/progress"
    const val MEDIA_SYNC_XFER_FILE_END = "/mediasync/xfer/file/end"
    const val MEDIA_SYNC_XFER_FILE_ACK = "/mediasync/xfer/file/ack"
    const val MEDIA_SYNC_XFER_FILE_ERROR = "/mediasync/xfer/file/error"
    const val MEDIA_SYNC_XFER_DELETE_RESULT = "/mediasync/xfer/delete"
    const val MEDIA_SYNC_XFER_ABORT = "/mediasync/xfer/abort"
    const val MEDIA_SYNC_XFER_BYE = "/mediasync/xfer/bye"

    /** Our own bulk traffic, which the politeness layer must not mistake for somebody else's. */
    fun isMediaSyncTransferPath(path: String): Boolean =
        path == MEDIA_SYNC_XFER_PREFIX || path.startsWith("$MEDIA_SYNC_XFER_PREFIX/")
    const val GLASSES_WIFI_REQUEST = "/glasses/wifi/request"
    const val GLASSES_SELFARM_MANUAL = "/glasses/selfarm/manual"
    const val GLASSES_SELFARM_MANUAL_REPLY = "/glasses/selfarm/manual/reply"
    const val GLASSES_SETUP_NOTE = "/glasses/setup/note"
    const val GLASSES_SETUP_PAIRING_OFFER = "/glasses/setup/pairing/offer"
    const val GLASSES_SETUP_PAIRING_RESULT = "/glasses/setup/pairing/result"
    const val GLASSES_BRIGHTNESS_REQUEST = "/glasses/brightness/request"
    const val GLASSES_VOLUME_REQUEST = "/glasses/volume/request"
    const val GLASSES_DEVICE_INFO = "/glasses/device-info"
    const val WIRELESS_ADB_REQUEST = "/debug/adb/request"
    const val WIRELESS_ADB_REPLY = "/debug/adb/reply"

    /**
     * Phone hub to glasses hub only: the owner's switch for the boot-time repair of the
     * privileged helper, and the on-demand "repair now" with its reply. See
     * [GlassesRepairContract] for why the switch is persisted on the glasses.
     */
    const val GLASSES_REPAIR_CONFIG = "/glasses/repair/config"
    const val GLASSES_REPAIR_REQUEST = "/glasses/repair/request"
    const val GLASSES_REPAIR_REPLY = "/glasses/repair/reply"

    /**
     * Phone hub to glasses hub only: on-demand check for accessibility services other than
     * Nexus's own that are currently enabled on the glasses. See
     * [GlassesAccessibilityCheckContract].
     */
    const val GLASSES_ACCESSIBILITY_CHECK_REQUEST = "/glasses/accessibility-check/request"
    const val GLASSES_ACCESSIBILITY_CHECK_REPLY = "/glasses/accessibility-check/reply"

    /**
     * Phone hub to glasses hub only: read which input method the glasses use, or select Nexus's
     * own so the phone's Keyboard & remote can type into glasses fields. See
     * [GlassesKeyboardContract].
     */
    const val GLASSES_KEYBOARD_REQUEST = "/glasses/keyboard/request"
    const val GLASSES_KEYBOARD_REPLY = "/glasses/keyboard/reply"

    /**
     * Phone hub to glasses hub only: arm the native-assistant dismiss so an approved plugin
     * holding the ASSISTANT capability can replace Rokid's assistant with its own surface.
     * The gesture is consumed inside the ROM and never reaches our accessibility service, so the
     * phone — which the ROM does notify — is the only place that can tell the glasses to act.
     */
    const val GLASSES_ASSISTANT_DISMISS = "/glasses/assistant/dismiss"

    /**
     * Plugin to phone hub, `assistant` capability: read or set whether the assist button hands
     * over to the approved assistant plugin or stays with Rokid's own. The switch lives on the
     * phone because the phone is what the ROM notifies on that button; see
     * [AssistantTakeoverContract]. The reply is an owner-scoped direct reply, so it needs no
     * receive prefix.
     */
    const val ASSISTANT_TAKEOVER_REQUEST = "/assistant/takeover/request"
    const val ASSISTANT_TAKEOVER_REPLY = "/assistant/takeover/reply"

    /**
     * Skills: typed operations one plugin publishes and another invokes, always through the
     * phone hub, which stamps both identities. Client requests need `skills_client`; the
     * provider's result needs `skills_provider`; every delivery path is hub-only and owner-scoped.
     * See [com.anezium.rokidbus.shared.skills.SkillsContract]. Skill traffic never leaves the phone.
     */
    const val SKILLS_CATALOG_REQUEST = "/skills/catalog/request"
    const val SKILLS_CATALOG_REPLY = "/skills/catalog/reply"
    const val SKILLS_INVOKE = "/skills/invoke"
    const val SKILLS_CANCEL = "/skills/cancel"
    const val SKILLS_SESSION_CLOSE = "/skills/session/close"
    const val SKILLS_RESULT = "/skills/result"
    const val SKILLS_PROVIDER_INVOKE = "/skills/provider/invoke"
    const val SKILLS_PROVIDER_CANCEL = "/skills/provider/cancel"
    const val SKILLS_PROVIDER_RESULT = "/skills/provider/result"

    /** Phone hub to glasses hub only; see [PhoneBatteryContract] for why it is not a plugin path. */
    const val PHONE_BATTERY = "/phone/battery"

    // Launcher bundle hub-to-hub controls. All live under the reserved `/core` root: no plugin can
    // send or receive them and no capability unlocks them.

    /** Phone to glasses: remove every notification-history entry of one owner. */
    const val CORE_NOTICE_PURGE = "/core/notice/purge"

    /** Phone to glasses: the user's quick-action approvals; see [QuickActionPolicyContract]. */
    const val CORE_POLICY_QUICK_ACTIONS = "/core/policy/quick-actions"
    const val CORE_LAUNCHER_FAVOURITES = "/core/launcher/favourites"

    /** Composer capture engines; see [ComposeContract] for direction and payloads. */
    const val CORE_COMPOSE_DICTATE_START = "/core/compose/dictate/start"
    const val CORE_COMPOSE_DICTATE_PARTIAL = "/core/compose/dictate/partial"
    const val CORE_COMPOSE_DICTATE_FINAL = "/core/compose/dictate/final"
    const val CORE_COMPOSE_DICTATE_STOP = "/core/compose/dictate/stop"
    const val CORE_COMPOSE_TYPE_START = "/core/compose/type/start"
    const val CORE_COMPOSE_TYPE_TEXT = "/core/compose/type/text"
    const val CORE_COMPOSE_TYPE_DONE = "/core/compose/type/done"
    const val CORE_COMPOSE_TYPE_FINISH = "/core/compose/type/finish"
    const val CORE_COMPOSE_TYPE_CANCEL = "/core/compose/type/cancel"

    /** Ambient presentation preferences; see [AmbientPreferencesContract]. */
    const val CORE_AMBIENT_SIZES_SET = "/core/ambient/sizes/set"
    const val CORE_AMBIENT_SIZES = "/core/ambient/sizes"
    const val CORE_AMBIENT_POLICY = "/core/ambient/policy"
    const val PLUGIN_OPEN = "/system/plugin/open"
    const val PLUGIN_CLOSE = "/system/plugin/close"
    const val PLUGIN_INPUT = "/system/plugin/input"
    const val PLUGIN_REGISTRATION = "/system/plugin/registration"
    const val HUB_CAPABILITIES = "/system/hub/capabilities"
    const val ERROR = "/error"

    /**
     * Every `/mediasync/…` path is capability-protected: photo sync moves the wearer's private
     * captures, so an unapproved plugin must not even observe the traffic.
     */
    fun isProtectedMediaSyncPath(path: String): Boolean =
        path == "/mediasync" || path.startsWith("/mediasync/")

    /**
     * The media-sync paths that only the two hubs may originate. An approved photo-sync plugin
     * drives sync through [MEDIA_SYNC_SETTINGS] and [MEDIA_SYNC_NOW]; it can never forge a link
     * offer, a glasses config push, or a status update.
     */
    fun isHubOnlyMediaSyncPath(path: String): Boolean =
        isProtectedMediaSyncPath(path) &&
            !matchesMediaSyncPath(path, MEDIA_SYNC_SETTINGS) &&
            !matchesMediaSyncPath(path, MEDIA_SYNC_NOW)

    private fun matchesMediaSyncPath(path: String, base: String): Boolean =
        path == base || path.startsWith("$base/")

    fun isProtectedCameraPath(path: String): Boolean =
        path.startsWith("/camera/vision/") ||
            path == CAMERA_SESSION_STATE || path.startsWith("$CAMERA_SESSION_STATE/") ||
            path == CAMERA_LINK_OFFER || path.startsWith("$CAMERA_LINK_OFFER/") ||
            path == CAMERA_FREEZE_RESULT || path.startsWith("$CAMERA_FREEZE_RESULT/") ||
            path == CAMERA_FREEZE_IMAGE_CHUNK || path.startsWith("$CAMERA_FREEZE_IMAGE_CHUNK/") ||
            path == CAMERA_FREEZE_IMAGE_ACK || path.startsWith("$CAMERA_FREEZE_IMAGE_ACK/") ||
            path == CAMERA_OVERLAY || path.startsWith("$CAMERA_OVERLAY/") ||
            path == CAMERA_SNAPSHOT_REQUEST || path.startsWith("$CAMERA_SNAPSHOT_REQUEST/") ||
            path == CAMERA_SNAPSHOT_RESULT || path.startsWith("$CAMERA_SNAPSHOT_RESULT/") ||
            path == CAMERA_SNAPSHOT_ERROR || path.startsWith("$CAMERA_SNAPSHOT_ERROR/")
}

object BusCapabilityBits {
    const val GLASSES_VISION_STREAM = 1 shl 19
    /** Glasses-only support for the dedicated audio socket; not a plugin capability. */
    const val GLASSES_AUDIO_RELAY = 1 shl 18
    const val IMAGE_SURFACE = 1 shl 1
    const val CAMERA_CONSUMER_READY = 1 shl 2
    const val CAMERA_FROZEN_SPP = 1 shl 3
    const val CAMERA_LOHS_REVERSE_REQUIRED = 1 shl 4
    const val PIN_SURFACE = 1 shl 5
    const val NOTICE_SURFACE = 1 shl 6
    const val ACTIVITY_SURFACE = 1 shl 7
    const val PHONE_ASSISTED_SETUP = 1 shl 8
    const val TTS = 1 shl 9
    const val INK_SURFACE = 1 shl 10
    const val EDITABLE_SURFACE = 1 shl 11
    const val ACTIVITY_EXTRAS = 1 shl 12

    /** Glasses only: the hub serves the private `/core/files` explorer routes. */
    const val GLASSES_FILES = 1 shl 13

    /** Glasses only: the explorer can move a transfer's bytes over a Wi-Fi lane. */
    const val GLASSES_FILES_LANE = 1 shl 14

    /** Phone-hosted fast file lanes when no shared Wi-Fi lane is available. */
    const val GLASSES_FILES_HOTSPOT = 1 shl 15

    /**
     * The launcher bundle of [LauncherInteractiveContract]: interactive activities, typed and quick
     * actions, the conversation, media and route page bodies, notice destinations and withdrawal.
     * Exposed to plugins only when both hubs negotiated it, like [ACTIVITY_EXTRAS].
     */
    const val LAUNCHER_INTERACTIVE = 1 shl 16

    /** Rendered map feedback v1 AND in-map attribution, negotiated through both hubs. */
    const val RENDERED_MAP = 1 shl 17
}

object LinkStateBits {
    const val CXR_CONTROL_UP = 1
    const val SPP_DATA_UP = 2
    const val GLASSES_BT_BONDED_OR_PHONE_CONNECTED = 4
    const val GLASSES_WORN = 8
}
