package com.slimdash.satellite.esphome

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/** What the device says about itself (DeviceInfoResponse and mDNS). */
class DeviceInfo(
    /** Host name, letters, digits and '-' only (e.g. "slimdash-kitchen"). */
    val name: String,
    val friendlyName: String,
    /** "AA:BB:CC:DD:EE:FF" */
    val macAddress: String,
    /** Hardware, e.g. "Samsung SM-T210". */
    val hardware: String,
    val projectVersion: String,
    val compilationTime: String = "",
    /** ESPHome version announced to Home Assistant, which uses it to know which features exist. */
    val esphomeVersion: String = EspHomeServer.ESPHOME_COMPAT_VERSION,
) {
    /**
     * Home Assistant shows "manufacturer.model" of project_name as the device's maker and model,
     * and "project_version (ESPHome x)" as its firmware: "SlimDash" / "Satellite (Samsung SM-T210)".
     * The model part must not contain '.', which separates the two.
     */
    val projectName: String get() = "SlimDash.Satellite (${hardware.replace('.', ' ')})"
}

/** What a Bluetooth Low Energy device broadcast, as received ([data]: its fields, 62 bytes at most). */
class BluetoothAdvertisement(val address: Long, val rssi: Int, val data: ByteArray)

/** Log levels of the ESPHome API. */
enum class LogLevel(val value: Int) { NONE(0), ERROR(1), WARN(2), INFO(3), CONFIG(4), DEBUG(5), VERBOSE(6) }

/**
 * ESPHome native API server: Home Assistant connects to it (TCP 6053).
 * One thread per connection; entity updates are pushed to every subscribed client.
 *
 * @param psk 32-byte Noise key, or null for the plaintext protocol.
 */
class EspHomeServer(
    val info: DeviceInfo,
    private val psk: ByteArray?,
    val port: Int = DEFAULT_PORT,
    private val log: (LogLevel, String) -> Unit = { _, _ -> },
) {
    private val entities = CopyOnWriteArrayList<Entity>()
    private val connections = CopyOnWriteArrayList<Connection>()
    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false

    /**
     * States and log lines are written to the sockets on this thread, in order: publish() may be called from any
     * thread, including Android's main thread, where network access is forbidden (the connection would be closed).
     */
    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "esphome-send").apply { isDaemon = true }
    }

    val encrypted: Boolean get() = psk != null

    /** Address of the Bluetooth proxy, null without one. Home Assistant reads it when it connects. */
    @Volatile var bluetoothMac: String? = null

    /** Called when a client starts or stops listening to Bluetooth, see [bluetoothListeners]. */
    @Volatile var onBluetoothListeners: (() -> Unit)? = null
    val bluetoothListeners: Boolean get() = connections.any { it.subscribedBluetooth }
    private val bluetoothQueued = java.util.concurrent.atomic.AtomicInteger()

    /** Passes advertisements on to the clients that listen; dropped when the network does not follow. */
    fun sendBluetooth(advertisements: List<BluetoothAdvertisement>) {
        if (!bluetoothListeners || bluetoothQueued.get() >= MAX_BLUETOOTH_QUEUED) return
        bluetoothQueued.incrementAndGet()
        sender.execute {
            try {
                for (some in advertisements.chunked(BLUETOOTH_BATCH)) {
                    val packet = Packet(Msg.BLUETOOTH_RAW_ADVERTISEMENTS, proto {
                        for (a in some) bytes(1, proto {
                            uint64(1, a.address)
                            sint32(2, a.rssi)
                            bytes(4, a.data, force = true)
                        }, force = true)
                    })
                    connections.forEach { if (it.subscribedBluetooth) it.send(packet) }
                }
            } finally {
                bluetoothQueued.decrementAndGet()
            }
        }
    }

    fun addEntity(entity: Entity) {
        require(entities.none { it.key == entity.key }) { "Duplicate entity ${entity.objectId}" }
        entity.server = this
        entities.add(entity)
    }

    /**
     * Adds [entity] and its [companions] only once it has a first value: Android declares hardware that some devices
     * do not have, and their entities would stay "unknown" for ever. [known]: it had a value before, it is added now,
     * as Home Assistant forgets (name, area…) an entity that is missing from the list. [onKnown]: to remember it.
     */
    fun addEntityOnceKnown(entity: StatefulEntity<*>, companions: List<Entity>, known: Boolean, onKnown: () -> Unit) {
        val all = listOf(entity) + companions
        if (known) return all.forEach { addEntity(it) }
        entity.onFirstValue = {
            all.forEach { addEntity(it) }
            onKnown()
            if (running) listAgain()
        }
    }

    private val listingAgain = java.util.concurrent.atomic.AtomicBoolean()

    /** Home Assistant reads the list when it connects: one reconnection for the entities that come together. */
    private fun listAgain() {
        if (!listingAgain.compareAndSet(false, true)) return
        Thread({
            Thread.sleep(LIST_AGAIN_MS)
            listingAgain.set(false)
            log(LogLevel.INFO, "New entities: Home Assistant reconnects to read them")
            dropClients()
        }, "esphome-list").apply { isDaemon = true }.start()
    }

    fun start() {
        if (running) return
        val socket = ServerSocket()
        socket.reuseAddress = true
        try {
            socket.bind(InetSocketAddress(port))
        } catch (e: IOException) {
            socket.close()
            throw e
        }
        serverSocket = socket
        running = true
        Thread({ acceptLoop(socket) }, "esphome-accept").apply { isDaemon = true }.start()
        log(LogLevel.INFO, "ESPHome API listening on port $port (${if (encrypted) "encrypted" else "plaintext"})")
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: IOException) {}
        connections.forEach { it.close() }
        connections.clear()
    }

    val clientCount: Int get() = connections.size

    /** Closes the client connections: Home Assistant reconnects and reads the entities again (new options). */
    fun dropClients() {
        connections.forEach { it.close() }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try { socket.accept() } catch (e: IOException) { break }
            val conn = Connection(client)
            connections.add(conn)
            Thread({ conn.run() }, "esphome-client").apply { isDaemon = true }.start()
        }
    }

    internal fun pushState(entity: Entity) {
        val packet = entity.statePacket() ?: return
        sender.execute { connections.forEach { if (it.subscribedStates) it.send(packet) } }
    }

    /** Sends a log line to the clients that subscribed to logs. */
    fun sendLog(level: LogLevel, message: String) {
        val packet = Packet(Msg.SUBSCRIBE_LOGS_RESPONSE, proto {
            uint32(1, level.value)
            bytes(3, message.toByteArray(Charsets.UTF_8), force = true)
        })
        sender.execute { connections.forEach { if (it.logLevel >= level.value) it.send(packet) } }
    }

    private inner class Connection(private val socket: Socket) {
        @Volatile var subscribedStates = false
        @Volatile var logLevel = 0
        @Volatile var subscribedBluetooth = false
        private val peer = socket.remoteSocketAddress.toString()
        private lateinit var codec: FrameCodec

        fun run() {
            try {
                socket.tcpNoDelay = true
                val input = BufferedInputStream(socket.getInputStream())
                val output = BufferedOutputStream(socket.getOutputStream())
                codec = if (psk != null) NoiseCodec(input, output, psk, info.name, info.macAddress)
                else PlainCodec(input, output)
                if (!codec.handshake()) {
                    log(LogLevel.WARN, "Handshake failed with $peer (wrong encryption key?)")
                    return
                }
                while (running) handle(codec.read())
            } catch (e: Exception) {
                if (running && e !is java.io.EOFException) log(LogLevel.DEBUG, "Connection $peer closed: $e")
            } finally {
                close()
            }
        }

        fun send(packet: Packet) {
            try {
                synchronized(this) { codec.write(packet) }
            } catch (e: Exception) {
                log(LogLevel.WARN, "Sending to $peer failed, connection closed: $e")
                close()
            }
        }

        fun close() {
            connections.remove(this)
            try { socket.close() } catch (_: IOException) {}
            listenBluetooth(false)
        }

        private fun listenBluetooth(on: Boolean) {
            if (subscribedBluetooth == on) return
            subscribedBluetooth = on
            onBluetoothListeners?.invoke()
        }

        /** Cameras sending an image now, and whether another one was asked meanwhile. */
        private val sending = HashMap<CameraEntity, Boolean>()

        /**
         * One image from each camera, captured on its own thread: the connection keeps reading meanwhile.
         * One at a time for a camera: the pieces of two images would mix, and Home Assistant joins them by key.
         */
        private fun sendCameraImages() = entities.filterIsInstance<CameraEntity>().forEach { cam ->
            synchronized(sending) {
                if (cam in sending) { sending[cam] = true; return@forEach }
                sending[cam] = false
            }
            Thread({ sendImages(cam) }, "camera-image").apply { isDaemon = true }.start()
        }

        private fun sendImages(cam: CameraEntity) {
            while (true) {
                val startedAt = System.nanoTime()
                val jpeg = try { cam.capture() } catch (e: Exception) { log(LogLevel.WARN, "Camera '${cam.name}': $e"); null }
                if (jpeg != null && jpeg.isNotEmpty()) cam.imagePackets(jpeg).forEach { send(it) }
                Thread.sleep((cam.paceMs - (System.nanoTime() - startedAt) / 1_000_000).coerceAtLeast(MIN_PAUSE_MS))
                synchronized(sending) {
                    if (sending[cam] != true || this !in connections) { sending.remove(cam); return }
                    sending[cam] = false
                }
            }
        }

        private fun handle(p: Packet) {
            when (p.type) {
                Msg.HELLO_REQUEST -> {
                    val m = ProtoMessage(p.data)
                    log(LogLevel.INFO, "Client '${m.string(1)}' connected from $peer")
                    send(Packet(Msg.HELLO_RESPONSE, proto {
                        uint32(1, API_VERSION_MAJOR)
                        uint32(2, API_VERSION_MINOR)
                        string(3, "SlimDash Satellite ${info.projectVersion}", force = true)
                        string(4, info.name, force = true)
                    }))
                }
                Msg.AUTHENTICATION_REQUEST -> send(Packet(Msg.AUTHENTICATION_RESPONSE, ByteArray(0)))
                Msg.DISCONNECT_REQUEST -> {
                    send(Packet(Msg.DISCONNECT_RESPONSE, ByteArray(0)))
                    close()
                }
                Msg.PING_REQUEST -> send(Packet(Msg.PING_RESPONSE, ByteArray(0)))
                Msg.DEVICE_INFO_REQUEST -> send(Packet(Msg.DEVICE_INFO_RESPONSE, proto {
                    string(2, info.name, force = true)
                    string(3, info.macAddress, force = true)
                    string(4, info.esphomeVersion, force = true)
                    string(5, info.compilationTime, force = true)
                    string(6, info.hardware, force = true)
                    string(8, info.projectName, force = true)
                    string(9, info.projectVersion, force = true)
                    string(12, "SlimDash", force = true)
                    string(13, info.friendlyName, force = true)
                    bluetoothMac?.let { uint32(15, BLUETOOTH_FEATURES); string(18, it) }
                    bool(19, psk != null)
                }))
                // Home Assistant 2026.12+ waits for this reply (10 s timeout).
                Msg.DEVICE_CAPABILITIES_REQUEST -> send(Packet(Msg.DEVICE_CAPABILITIES_RESPONSE, proto {
                    bluetoothMac?.let { mac -> bytes(1, proto { uint32(1, BLUETOOTH_FEATURES); string(2, mac) }) }
                }))
                Msg.SUBSCRIBE_BLUETOOTH_REQUEST -> if (bluetoothMac != null) listenBluetooth(true)
                Msg.UNSUBSCRIBE_BLUETOOTH_REQUEST -> listenBluetooth(false)
                Msg.LIST_ENTITIES_REQUEST -> {
                    entities.forEach { send(it.listEntitiesPacket()) }
                    send(Packet(Msg.LIST_ENTITIES_DONE, ByteArray(0)))
                }
                Msg.SUBSCRIBE_STATES_REQUEST -> {
                    subscribedStates = true
                    entities.forEach { e -> e.statePacket()?.let { send(it) } }
                    // Home Assistant shows a camera as unavailable until it got one image from it.
                    sendCameraImages()
                }
                Msg.SUBSCRIBE_LOGS_REQUEST -> logLevel = ProtoMessage(p.data).uint32(1)
                Msg.CAMERA_IMAGE_REQUEST -> {
                    if (ProtoMessage(p.data).bool(2)) entities.forEach { (it as? CameraEntity)?.onLive?.invoke() }
                    sendCameraImages()
                }
                else -> {
                    // A command for an entity, or a message we do not support (ignored, as ESPHome does).
                    val m = ProtoMessage(p.data)
                    val entity = entities.firstOrNull { it.commandType == p.type && it.key == m.fixed32(1) }
                    if (entity != null) {
                        log(LogLevel.DEBUG, "Command for '${entity.name}'")
                        try { entity.onCommand(m) } catch (e: Exception) { log(LogLevel.ERROR, "Command error on '${entity.name}': $e") }
                    }
                }
            }
        }
    }

    companion object {
        const val DEFAULT_PORT = 6053
        private const val MIN_PAUSE_MS = 10L
        private const val LIST_AGAIN_MS = 1000L
        /** Passive scan (1) and raw advertisements (32): no connection to the devices. */
        private const val BLUETOOTH_FEATURES = 1 or 32
        private const val BLUETOOTH_BATCH = 16
        private const val MAX_BLUETOOTH_QUEUED = 20
        const val API_VERSION_MAJOR = 1
        const val API_VERSION_MINOR = 20
        const val ESPHOME_COMPAT_VERSION = "2026.12.0"
        const val NOISE_PROTOCOL = "Noise_NNpsk0_25519_ChaChaPoly_SHA256"

        /** mDNS TXT records Home Assistant reads when it discovers the device. */
        fun mdnsTxt(info: DeviceInfo, encrypted: Boolean): Map<String, String> {
            val txt = linkedMapOf(
                "friendly_name" to info.friendlyName,
                "version" to info.esphomeVersion,
                "mac" to info.macAddress.replace(":", "").lowercase(),
                "platform" to "Android",
                "board" to info.hardware,
                "network" to "wifi",
                "project_name" to info.projectName,
                "project_version" to info.projectVersion,
            )
            if (encrypted) txt["api_encryption"] = NOISE_PROTOCOL
            else txt["api_encryption_supported"] = NOISE_PROTOCOL
            return txt
        }
    }
}
