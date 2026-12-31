package com.slimdash.satellite.esphome

/** Message type numbers of the ESPHome API (esphome/components/api/api.proto). */
object Msg {
    const val HELLO_REQUEST = 1
    const val HELLO_RESPONSE = 2
    const val AUTHENTICATION_REQUEST = 3
    const val AUTHENTICATION_RESPONSE = 4
    const val DISCONNECT_REQUEST = 5
    const val DISCONNECT_RESPONSE = 6
    const val PING_REQUEST = 7
    const val PING_RESPONSE = 8
    const val DEVICE_INFO_REQUEST = 9
    const val DEVICE_INFO_RESPONSE = 10
    const val LIST_ENTITIES_REQUEST = 11
    const val LIST_ENTITIES_BINARY_SENSOR = 12
    const val LIST_ENTITIES_LIGHT = 15
    const val LIST_ENTITIES_SENSOR = 16
    const val LIST_ENTITIES_SWITCH = 17
    const val LIST_ENTITIES_TEXT_SENSOR = 18
    const val LIST_ENTITIES_DONE = 19
    const val SUBSCRIBE_STATES_REQUEST = 20
    const val BINARY_SENSOR_STATE = 21
    const val LIGHT_STATE = 24
    const val SENSOR_STATE = 25
    const val SWITCH_STATE = 26
    const val TEXT_SENSOR_STATE = 27
    const val SUBSCRIBE_LOGS_REQUEST = 28
    const val SUBSCRIBE_LOGS_RESPONSE = 29
    const val LIGHT_COMMAND = 32
    const val SWITCH_COMMAND = 33
    const val LIST_ENTITIES_CAMERA = 43
    const val LIST_ENTITIES_SERVICES = 41
    const val EXECUTE_SERVICE = 42
    const val LIST_ENTITIES_MEDIA_PLAYER = 63
    const val MEDIA_PLAYER_STATE = 64
    const val MEDIA_PLAYER_COMMAND = 65
    const val CAMERA_IMAGE_RESPONSE = 44
    const val CAMERA_IMAGE_REQUEST = 45
    const val SUBSCRIBE_BLUETOOTH_REQUEST = 66
    const val UNSUBSCRIBE_BLUETOOTH_REQUEST = 87
    const val BLUETOOTH_RAW_ADVERTISEMENTS = 93
    const val LIST_ENTITIES_NUMBER = 49
    const val NUMBER_STATE = 50
    const val NUMBER_COMMAND = 51
    const val LIST_ENTITIES_SELECT = 52
    const val SELECT_STATE = 53
    const val SELECT_COMMAND = 54
    const val LIST_ENTITIES_BUTTON = 61
    const val BUTTON_COMMAND = 62
    const val LIST_ENTITIES_TEXT = 97
    const val TEXT_STATE = 98
    const val TEXT_COMMAND = 99
    const val LIST_ENTITIES_TIME = 103
    const val TIME_STATE = 104
    const val TIME_COMMAND = 105
    const val LIST_ENTITIES_UPDATE = 116
    const val UPDATE_STATE = 117
    const val UPDATE_COMMAND = 118
    const val DEVICE_CAPABILITIES_REQUEST = 149
    const val DEVICE_CAPABILITIES_RESPONSE = 150
}

enum class EntityCategory(val value: Int) { NONE(0), CONFIG(1), DIAGNOSTIC(2) }

enum class StateClass(val value: Int) { NONE(0), MEASUREMENT(1), TOTAL_INCREASING(2), TOTAL(3) }

enum class NumberMode(val value: Int) { AUTO(0), BOX(1), SLIDER(2) }

/** Fields shared by every entity. */
open class EntityMeta(
    val objectId: String,
    open val name: String,
    val icon: String? = null,
    val category: EntityCategory = EntityCategory.NONE,
    /** Hidden in Home Assistant until the user enables it. */
    val disabledByDefault: Boolean = false,
    val deviceClass: String? = null,
)

/**
 * Base of all entities. The key is derived from the object id, like ESPHome does (FNV-1).
 * Commands from Home Assistant arrive on a network thread: callbacks must hand UI work to the main thread.
 * A controllable entity does not change its state by itself: the app calls publish() once the change is applied.
 */
abstract class Entity(val meta: EntityMeta) {
    val objectId: String get() = meta.objectId
    val name: String get() = meta.name
    val key: Int = fnv1(meta.objectId)
    internal var server: EspHomeServer? = null

    abstract fun listEntitiesPacket(): Packet

    /** Current state, or null for entities without a state (buttons). */
    abstract fun statePacket(): Packet?

    /** Message type of the commands for this entity, or 0 if it takes none. */
    internal open val commandType: Int get() = 0

    internal open fun onCommand(m: ProtoMessage) {}

    protected fun pushState() { server?.pushState(this) }

    companion object {
        fun fnv1(s: String): Int {
            var hash = 2166136261L.toInt()
            for (b in s.toByteArray(Charsets.UTF_8)) {
                hash *= 16777619
                hash = hash xor (b.toInt() and 0xFF)
            }
            return hash
        }
    }
}

/** Entity holding one value of type T; null means "unknown" in Home Assistant. */
abstract class StatefulEntity<T : Any>(meta: EntityMeta) : Entity(meta) {
    @Volatile var value: T? = null
        private set

    /** Sets the value and sends it to Home Assistant if it changed. */
    fun publish(newValue: T?) {
        if (newValue == value && statePublished) return
        value = newValue
        statePublished = true
        pushState()
        if (newValue != null) onFirstValue?.let { onFirstValue = null; it() }
    }

    /** See [EspHomeServer.addEntityOnceKnown]. */
    @Volatile internal var onFirstValue: (() -> Unit)? = null

    @Volatile private var statePublished = false
}

class SensorEntity(
    meta: EntityMeta,
    val unit: String? = null,
    val stateClass: StateClass = StateClass.MEASUREMENT,
    val accuracyDecimals: Int = 0,
) : StatefulEntity<Float>(meta) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_SENSOR, proto {
        string(1, objectId)
        fixed32(2, key, force = true)
        string(3, name, force = true)
        string(5, meta.icon)
        string(6, unit)
        int32(7, accuracyDecimals)
        string(9, meta.deviceClass)
        uint32(10, stateClass.value)
        bool(12, meta.disabledByDefault)
        uint32(13, meta.category.value)
    })

    override fun statePacket(): Packet {
        val v = value
        return Packet(Msg.SENSOR_STATE, proto {
            fixed32(1, key, force = true)
            if (v != null && !v.isNaN()) float(2, v) else bool(3, true)
        })
    }
}

class BinarySensorEntity(meta: EntityMeta) : StatefulEntity<Boolean>(meta) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_BINARY_SENSOR, proto {
        string(1, objectId)
        fixed32(2, key, force = true)
        string(3, name, force = true)
        string(5, meta.deviceClass)
        bool(7, meta.disabledByDefault)
        string(8, meta.icon)
        uint32(9, meta.category.value)
    })

    override fun statePacket(): Packet {
        val v = value
        return Packet(Msg.BINARY_SENSOR_STATE, proto {
            fixed32(1, key, force = true)
            if (v != null) bool(2, v) else bool(3, true)
        })
    }
}

class TextSensorEntity(meta: EntityMeta) : StatefulEntity<String>(meta) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_TEXT_SENSOR, proto {
        string(1, objectId)
        fixed32(2, key, force = true)
        string(3, name, force = true)
        string(5, meta.icon)
        bool(6, meta.disabledByDefault)
        uint32(7, meta.category.value)
        string(8, meta.deviceClass)
    })

    override fun statePacket(): Packet {
        val v = value
        return Packet(Msg.TEXT_SENSOR_STATE, proto {
            fixed32(1, key, force = true)
            if (v != null) string(2, v) else bool(3, true)
        })
    }
}

class SwitchEntity(
    meta: EntityMeta,
    val onCommand: (Boolean) -> Unit,
) : StatefulEntity<Boolean>(meta) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_SWITCH, proto {
        string(1, objectId)
        fixed32(2, key, force = true)
        string(3, name, force = true)
        string(5, meta.icon)
        bool(7, meta.disabledByDefault)
        uint32(8, meta.category.value)
        string(9, meta.deviceClass)
    })

    override fun statePacket(): Packet {
        val v = value
        return Packet(Msg.SWITCH_STATE, proto {
            fixed32(1, key, force = true)
            if (v != null) bool(2, v) else bool(4, true)
        })
    }

    override val commandType get() = Msg.SWITCH_COMMAND
    override fun onCommand(m: ProtoMessage) = onCommand(m.bool(2))
}

/** A choice among options. The options can change: Home Assistant reloads the device to see them. */
class SelectEntity(
    meta: EntityMeta,
    @Volatile var options: List<String>,
    val onCommand: (String) -> Unit,
) : StatefulEntity<String>(meta) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_SELECT, proto {
        string(1, objectId)
        fixed32(2, key, force = true)
        string(3, name, force = true)
        string(5, meta.icon)
        options.forEach { string(6, it, force = true) }
        bool(7, meta.disabledByDefault)
        uint32(8, meta.category.value)
    })

    override fun statePacket(): Packet {
        val v = value
        return Packet(Msg.SELECT_STATE, proto {
            fixed32(1, key, force = true)
            if (v != null) string(2, v) else bool(3, true)
        })
    }

    override val commandType get() = Msg.SELECT_COMMAND
    override fun onCommand(m: ProtoMessage) = onCommand(m.string(2))
}

class TextEntity(
    meta: EntityMeta,
    val maxLength: Int = 255,
    val pattern: String? = null,
    val password: Boolean = false,
    val onCommand: (String) -> Unit,
) : StatefulEntity<String>(meta) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_TEXT, proto {
        string(1, objectId)
        fixed32(2, key, force = true)
        string(3, name, force = true)
        string(5, meta.icon)
        bool(6, meta.disabledByDefault)
        uint32(7, meta.category.value)
        uint32(9, maxLength)
        string(10, pattern)
        uint32(11, if (password) 1 else 0)
    })

    override fun statePacket(): Packet {
        val v = value
        return Packet(Msg.TEXT_STATE, proto {
            fixed32(1, key, force = true)
            if (v != null) string(2, v) else bool(3, true)
        })
    }

    override val commandType get() = Msg.TEXT_COMMAND
    override fun onCommand(m: ProtoMessage) = onCommand(m.string(2))
}

class NumberEntity(
    meta: EntityMeta,
    val min: Float,
    val max: Float,
    val step: Float = 1f,
    val unit: String? = null,
    val mode: NumberMode = NumberMode.AUTO,
    val onCommand: (Float) -> Unit,
) : StatefulEntity<Float>(meta) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_NUMBER, proto {
        string(1, objectId)
        fixed32(2, key, force = true)
        string(3, name, force = true)
        string(5, meta.icon)
        float(6, min)
        float(7, max)
        float(8, step)
        bool(9, meta.disabledByDefault)
        uint32(10, meta.category.value)
        string(11, unit)
        uint32(12, mode.value)
        string(13, meta.deviceClass)
    })

    override fun statePacket(): Packet {
        val v = value
        return Packet(Msg.NUMBER_STATE, proto {
            fixed32(1, key, force = true)
            if (v != null && !v.isNaN()) float(2, v) else bool(3, true)
        })
    }

    override val commandType get() = Msg.NUMBER_COMMAND
    override fun onCommand(m: ProtoMessage) = onCommand(m.float(2))
}

class ButtonEntity(
    meta: EntityMeta,
    val onPress: () -> Unit,
) : Entity(meta) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_BUTTON, proto {
        string(1, objectId)
        fixed32(2, key, force = true)
        string(3, name, force = true)
        string(5, meta.icon)
        bool(6, meta.disabledByDefault)
        uint32(7, meta.category.value)
        string(8, meta.deviceClass)
    })

    override fun statePacket(): Packet? = null

    override val commandType get() = Msg.BUTTON_COMMAND
    override fun onCommand(m: ProtoMessage) = onPress()
}

/** State of a dimmable light: on or off, and a brightness from 0 to 1 (kept while off). */
data class LightState(val on: Boolean, val brightness: Float)

/**
 * A dimmable light (color mode "brightness" only). A command carries only what changed:
 * [onCommand] gets null for the part Home Assistant did not send.
 */
class LightEntity(
    meta: EntityMeta,
    val onCommand: (on: Boolean?, brightness: Float?) -> Unit,
) : StatefulEntity<LightState>(meta) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_LIGHT, proto {
        string(1, objectId)
        fixed32(2, key, force = true)
        string(3, name, force = true)
        uint32(12, COLOR_MODE_BRIGHTNESS)
        bool(5, true) // legacy clients
        bool(13, meta.disabledByDefault)
        string(14, meta.icon)
        uint32(15, meta.category.value)
    })

    override fun statePacket(): Packet {
        val v = value ?: LightState(false, 1f)
        return Packet(Msg.LIGHT_STATE, proto {
            fixed32(1, key, force = true)
            bool(2, v.on)
            float(3, v.brightness)
            uint32(11, COLOR_MODE_BRIGHTNESS)
        })
    }

    override val commandType get() = Msg.LIGHT_COMMAND
    override fun onCommand(m: ProtoMessage) = onCommand(
        if (m.bool(2)) m.bool(3) else null,
        if (m.bool(4)) m.float(5) else null,
    )

    companion object {
        private const val COLOR_MODE_BRIGHTNESS = 3
    }
}

/** A time of day (hours and minutes), as the "time" entity of Home Assistant. Value: minutes after midnight. */
class TimeEntity(
    meta: EntityMeta,
    val onCommand: (minutes: Int) -> Unit,
) : StatefulEntity<Int>(meta) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_TIME, proto {
        string(1, objectId)
        fixed32(2, key, force = true)
        string(3, name, force = true)
        string(5, meta.icon)
        bool(6, meta.disabledByDefault)
        uint32(7, meta.category.value)
    })

    override fun statePacket(): Packet {
        val v = value
        return Packet(Msg.TIME_STATE, proto {
            fixed32(1, key, force = true)
            if (v == null) bool(2, true) else {
                uint32(3, v / 60)
                uint32(4, v % 60)
            }
        })
    }

    override val commandType get() = Msg.TIME_COMMAND
    override fun onCommand(m: ProtoMessage) = onCommand((m.uint32(2) * 60 + m.uint32(3)).coerceIn(0, 1439))
}

/**
 * A camera that gives still images (JPEG). Home Assistant asks every camera of the device at once (the request has
 * no key); [capture] runs on its own thread and returns null when no image is available.
 */
class CameraEntity(
    meta: EntityMeta,
    /** Shortest time between two images: a live view asks for the next one as soon as it has one. */
    val paceMs: Long = 1000,
    /** Home Assistant shows a live view, not one still image. The request does not say of which camera. */
    val onLive: () -> Unit = {},
    val capture: () -> ByteArray?,
) : Entity(meta) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_CAMERA, proto {
        string(1, objectId)
        fixed32(2, key, force = true)
        string(3, name, force = true)
        bool(5, meta.disabledByDefault)
        string(6, meta.icon)
        uint32(7, meta.category.value)
    })

    override fun statePacket(): Packet? = null

    /** The image as response packets, in chunks that fit a frame; the last one has "done". */
    internal fun imagePackets(jpeg: ByteArray): List<Packet> {
        val out = ArrayList<Packet>()
        var pos = 0
        do {
            val end = minOf(pos + CHUNK, jpeg.size)
            val part = jpeg.copyOfRange(pos, end)
            val last = end == jpeg.size
            out.add(Packet(Msg.CAMERA_IMAGE_RESPONSE, proto {
                fixed32(1, key, force = true)
                bytes(2, part)
                bool(3, last)
            }))
            pos = end
        } while (pos < jpeg.size)
        return out
    }

    companion object {
        private const val CHUNK = 16 * 1024
    }
}


enum class MediaState(val value: Int) { IDLE(1), PLAYING(2), PAUSED(3), ANNOUNCING(4) }

data class MediaPlayerState(val state: MediaState, val volume: Float, val muted: Boolean)

/** A command from Home Assistant; null parts were not sent. */
data class MediaPlayerCommand(val command: MediaCommand?, val volume: Float?, val url: String?, val announcement: Boolean)

enum class MediaCommand(val value: Int) {
    PLAY(0), PAUSE(1), STOP(2), MUTE(3), UNMUTE(4), TOGGLE(5), VOLUME_UP(6), VOLUME_DOWN(7), ENQUEUE(8);
    companion object { fun of(v: Int) = values().firstOrNull { it.value == v } }
}

/** An audio format the device plays; Home Assistant converts other media to it (its ffmpeg proxy). */
data class MediaFormat(val format: String, val sampleRate: Int = 0, val channels: Int = 0, val announcement: Boolean = false)

/** Speaker of the device, as the "media_player" entity of Home Assistant (play, pause, stop, volume, mute, announce). */
class MediaPlayerEntity(
    meta: EntityMeta,
    private val formats: List<MediaFormat>,
    val onCommand: (MediaPlayerCommand) -> Unit,
) : StatefulEntity<MediaPlayerState>(meta) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_MEDIA_PLAYER, proto {
        string(1, objectId)
        fixed32(2, key, force = true)
        string(3, name, force = true)
        string(5, meta.icon)
        bool(6, meta.disabledByDefault)
        uint32(7, meta.category.value)
        bool(8, true) // supports_pause, for older clients
        formats.forEach { f ->
            bytes(9, proto {
                string(1, f.format)
                uint32(2, f.sampleRate)
                uint32(3, f.channels)
                uint32(4, if (f.announcement) 1 else 0)
            }, force = true)
        }
        uint32(11, FEATURES)
    })

    override fun statePacket(): Packet {
        val v = value ?: MediaPlayerState(MediaState.IDLE, 1f, false)
        return Packet(Msg.MEDIA_PLAYER_STATE, proto {
            fixed32(1, key, force = true)
            uint32(2, v.state.value)
            float(3, v.volume)
            bool(4, v.muted)
        })
    }

    override val commandType get() = Msg.MEDIA_PLAYER_COMMAND
    override fun onCommand(m: ProtoMessage) = onCommand(MediaPlayerCommand(
        if (m.bool(2)) MediaCommand.of(m.uint32(3)) else null,
        if (m.bool(4)) m.float(5) else null,
        if (m.bool(6)) m.string(7) else null,
        m.bool(8) && m.bool(9),
    ))

    companion object {
        // Home Assistant's MediaPlayerEntityFeature: pause, volume set, mute, play media, volume step, stop, play,
        // browse media, announce.
        private const val FEATURES = (1 shl 0) or (1 shl 2) or (1 shl 3) or (1 shl 9) or (1 shl 10) or (1 shl 12) or
            (1 shl 14) or (1 shl 17) or (1 shl 20)
    }
}


enum class ActionArgType(val value: Int) { BOOL(0), INT(1), FLOAT(2), STRING(3) }

/**
 * An action that Home Assistant can call, named "esphome.<device>_<name>" there (ESPHome's user-defined
 * actions). Home Assistant requires every argument. [onExecute] gets the values in the order of [args]:
 * Boolean, Int, Float or String.
 */
class ActionEntity(
    name: String,
    private val args: List<Pair<String, ActionArgType>>,
    val onExecute: (List<Any>) -> Unit,
) : Entity(EntityMeta(name, name)) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_SERVICES, proto {
        string(1, name)
        fixed32(2, key, force = true)
        args.forEach { (argName, type) ->
            bytes(3, proto {
                string(1, argName)
                uint32(2, type.value)
            }, force = true)
        }
    })

    override fun statePacket(): Packet? = null

    override val commandType get() = Msg.EXECUTE_SERVICE
    override fun onCommand(m: ProtoMessage) {
        val values = m.repeated(2).map { ProtoMessage(it) }
        onExecute(args.mapIndexed { i, (_, type) ->
            val v = values.getOrNull(i)
            when (type) {
                ActionArgType.BOOL -> v?.bool(1) ?: false
                ActionArgType.INT -> if (v == null) 0 else if (v.has(5)) v.sint32(5) else v.uint32(2)
                ActionArgType.FLOAT -> v?.float(3) ?: 0f
                ActionArgType.STRING -> v?.string(4) ?: ""
            }
        })
    }
}

/** Versions of an [UpdateEntity]; [progress] from 0 to 1 while an update is being fetched, null otherwise. */
data class UpdateState(
    val current: String, val latest: String, val title: String, val summary: String, val url: String,
    val progress: Float? = null,
)

/** The "update" entity of Home Assistant: it tells that a new version exists. [onInstall] is its Install button. */
class UpdateEntity(
    meta: EntityMeta,
    val onInstall: () -> Unit,
    val onCheck: () -> Unit,
) : StatefulEntity<UpdateState>(meta) {
    override fun listEntitiesPacket() = Packet(Msg.LIST_ENTITIES_UPDATE, proto {
        string(1, objectId)
        fixed32(2, key, force = true)
        string(3, name, force = true)
        string(5, meta.icon)
        bool(6, meta.disabledByDefault)
        uint32(7, meta.category.value)
        string(8, meta.deviceClass)
    })

    override fun statePacket(): Packet {
        val v = value
        return Packet(Msg.UPDATE_STATE, proto {
            fixed32(1, key, force = true)
            if (v == null) bool(2, true) else {
                bool(3, v.progress != null)
                bool(4, v.progress != null)
                if (v.progress != null) float(5, v.progress * 100)
                string(6, v.current)
                string(7, v.latest)
                string(8, v.title)
                string(9, v.summary)
                string(10, v.url)
            }
        })
    }

    override val commandType get() = Msg.UPDATE_COMMAND
    override fun onCommand(m: ProtoMessage) = when (m.uint32(2)) {
        1 -> onInstall()
        2 -> onCheck()
        else -> {}
    }
}
