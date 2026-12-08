package com.tv360.bridge.atvremote

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

const val MAX_FRAME_BYTES = 65_536

const val POLO_PROTOCOL_VERSION = 2
const val POLO_STATUS_OK = 200
const val POLO_STATUS_ERROR = 400
const val POLO_STATUS_BAD_CONFIGURATION = 401
const val POLO_STATUS_BAD_SECRET = 402

const val POLO_ENCODING_HEXADECIMAL = 3
const val POLO_ROLE_INPUT = 1
const val POLO_ROLE_OUTPUT = 2

const val KEY_DIRECTION_START_LONG = 1
const val KEY_DIRECTION_END_LONG = 2
const val KEY_DIRECTION_SHORT = 3

data class PoloEncoding(
    val type: Int = 0,
    val symbolLength: Int = 0
)

data class PoloOptions(
    val inputEncodings: List<PoloEncoding> = emptyList(),
    val outputEncodings: List<PoloEncoding> = emptyList(),
    val preferredRole: Int = 0
)

enum class PoloPayloadType {
    NONE,
    PAIRING_REQUEST,
    PAIRING_REQUEST_ACK,
    OPTIONS,
    CONFIGURATION,
    CONFIGURATION_ACK,
    SECRET,
    SECRET_ACK
}

data class PoloOuter(
    val protocolVersion: Int = 0,
    val status: Int = 0,
    val payloadType: PoloPayloadType = PoloPayloadType.NONE,
    val serviceName: String = "",
    val clientName: String = "",
    val serverName: String = "",
    val options: PoloOptions? = null,
    val configurationEncoding: PoloEncoding? = null,
    val configurationRole: Int = 0,
    val secret: ByteArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PoloOuter) return false
        return protocolVersion == other.protocolVersion &&
            status == other.status &&
            payloadType == other.payloadType &&
            serviceName == other.serviceName &&
            clientName == other.clientName &&
            serverName == other.serverName &&
            options == other.options &&
            configurationEncoding == other.configurationEncoding &&
            configurationRole == other.configurationRole &&
            ((secret == null && other.secret == null) ||
                (secret != null && other.secret != null && secret.contentEquals(other.secret)))
    }

    override fun hashCode(): Int {
        var result = protocolVersion
        result = 31 * result + status
        result = 31 * result + payloadType.hashCode()
        result = 31 * result + serviceName.hashCode()
        result = 31 * result + clientName.hashCode()
        result = 31 * result + serverName.hashCode()
        result = 31 * result + (options?.hashCode() ?: 0)
        result = 31 * result + (configurationEncoding?.hashCode() ?: 0)
        result = 31 * result + configurationRole
        result = 31 * result + (secret?.contentHashCode() ?: 0)
        return result
    }
}

sealed class TvRemoteEvent {
    data class RemoteConfigure(
        val code1: Int = 0,
        val model: String = "",
        val vendor: String = "",
        val packageName: String = "",
        val appVersion: String = ""
    ) : TvRemoteEvent()

    data class RemoteSetActive(val active: Int = 0) : TvRemoteEvent()

    data class RemoteError(
        val value: Boolean = false,
        val nestedEvent: TvRemoteEvent? = null
    ) : TvRemoteEvent()

    data class RemotePingRequest(val val1: Int = 0, val val2: Int = 0) : TvRemoteEvent()

    data class RemotePingResponse(val val1: Int = 0) : TvRemoteEvent()

    data class RemoteKeyInject(val keyCode: Int = 0, val direction: Int = 0) : TvRemoteEvent()

    data class RemoteStart(val started: Boolean = false) : TvRemoteEvent()

    data class RemoteSetVolumeLevel(
        val playerModel: String = "",
        val volumeMax: Int = 0,
        val volumeLevel: Int = 0,
        val volumeMuted: Boolean = false
    ) : TvRemoteEvent()

    data class RemoteAppLinkLaunchRequest(val appLink: String = "") : TvRemoteEvent()

    data class Unknown(val fieldNumber: Int = 0) : TvRemoteEvent()
}

/**
 * Pure-Kotlin protobuf wire codec and varint length-delimited framing for Android TV Remote v2
 * (`polo.proto` on port 6467 and `remotemessage.proto` on port 6466).
 */
object ProtoWire {

    private const val WIRE_VARINT = 0
    private const val WIRE_FIXED64 = 1
    private const val WIRE_LENGTH_DELIMITED = 2
    private const val WIRE_FIXED32 = 5
    private const val MAX_ERROR_NESTING_DEPTH = 4

    /**
     * Writes an unsigned varint length prefix followed by [payload] and flushes [out].
     */
    fun writeFramed(out: OutputStream, payload: ByteArray) {
        if (payload.size > MAX_FRAME_BYTES) {
            throw IOException("Frame size ${payload.size} exceeds MAX_FRAME_BYTES ($MAX_FRAME_BYTES)")
        }
        val frame = ByteArrayOutputStream(5 + payload.size)
        writeRawVarint32(frame, payload.size)
        frame.write(payload)
        out.write(frame.toByteArray())
        out.flush()
    }

    /**
     * Reads one varint-length-prefixed frame from [input].
     * Returns `null` on clean EOF before the first byte of the next frame.
     * Throws [IOException] on truncated streams, malformed varints (> 5 bytes / > 32-bit), or size > [MAX_FRAME_BYTES].
     */
    fun readFramed(input: InputStream): ByteArray? {
        val first = input.read()
        if (first == -1) return null

        var length = 0
        for (idx in 0 until 5) {
            val b = if (idx == 0) {
                first
            } else {
                val next = input.read()
                if (next == -1) {
                    throw EOFException("Truncated varint frame header")
                }
                next
            }
            if (idx == 4) {
                if ((b and 0x80) != 0) {
                    throw IOException("Malformed frame length varint (> 5 bytes)")
                }
                if ((b and 0x78) != 0) {
                    throw IOException("Frame length overflows signed 32-bit int")
                }
            }
            length = length or ((b and 0x7F) shl (idx * 7))
            if ((b and 0x80) == 0) {
                break
            }
        }

        if (length < 0 || length > MAX_FRAME_BYTES) {
            throw IOException("Frame length $length exceeds MAX_FRAME_BYTES ($MAX_FRAME_BYTES)")
        }
        if (length == 0) return ByteArray(0)

        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read == -1) {
                throw EOFException("Truncated frame payload: expected $length bytes, got $offset")
            }
            offset += read
        }
        return buf
    }

    // ---- polo.proto (Port 6467) ----

    fun encodePairingRequest(
        serviceName: String = "atvremote",
        clientName: String = "TV360 Bridge"
    ): ByteArray = encodeOuterMessage(10) {
        writeString(1, serviceName)
        writeString(2, clientName)
    }

    fun encodePairingOptionsHex6(): ByteArray = encodeOuterMessage(20) {
        writeMessage(1) {
            writeVarint32(1, POLO_ENCODING_HEXADECIMAL)
            writeVarint32(2, 6)
        }
        writeVarint32(3, POLO_ROLE_INPUT)
    }

    fun encodePairingConfigHex6(): ByteArray = encodeOuterMessage(30) {
        writeMessage(1) {
            writeVarint32(1, POLO_ENCODING_HEXADECIMAL)
            writeVarint32(2, 6)
        }
        writeVarint32(2, POLO_ROLE_INPUT)
    }

    fun encodePairingSecret(secretBytes: ByteArray): ByteArray = encodeOuterMessage(40) {
        writeBytes(1, secretBytes)
    }

    fun decodeOuterMessage(bytes: ByteArray): PoloOuter {
        var protocolVersion = 0
        var status = 0
        var payloadType = PoloPayloadType.NONE
        var serviceName = ""
        var clientName = ""
        var serverName = ""
        var options: PoloOptions? = null
        var configurationEncoding: PoloEncoding? = null
        var configurationRole = 0
        var secret: ByteArray? = null

        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            when (field) {
                1 -> reader.readVarint32OrSkip(wire)?.let { protocolVersion = it }
                2 -> reader.readVarint32OrSkip(wire)?.let { status = it }
                10 -> reader.readBytesOrSkip(wire)?.let { sub ->
                    payloadType = PoloPayloadType.PAIRING_REQUEST
                    val pair = decodePairingRequest(sub)
                    serviceName = pair.first
                    clientName = pair.second
                }
                11 -> reader.readBytesOrSkip(wire)?.let { sub ->
                    payloadType = PoloPayloadType.PAIRING_REQUEST_ACK
                    serverName = decodeSingleStringField(sub, 1)
                }
                20 -> reader.readBytesOrSkip(wire)?.let { sub ->
                    payloadType = PoloPayloadType.OPTIONS
                    options = decodePoloOptions(sub)
                }
                30 -> reader.readBytesOrSkip(wire)?.let { sub ->
                    payloadType = PoloPayloadType.CONFIGURATION
                    val cfg = decodePoloConfiguration(sub)
                    configurationEncoding = cfg.first
                    configurationRole = cfg.second
                }
                31 -> reader.readBytesOrSkip(wire)?.let {
                    payloadType = PoloPayloadType.CONFIGURATION_ACK
                }
                40 -> reader.readBytesOrSkip(wire)?.let { sub ->
                    payloadType = PoloPayloadType.SECRET
                    secret = decodeSingleBytesField(sub, 1)
                }
                41 -> reader.readBytesOrSkip(wire)?.let { sub ->
                    payloadType = PoloPayloadType.SECRET_ACK
                    secret = decodeSingleBytesField(sub, 1)
                }
                else -> reader.skipField(wire)
            }
        }

        return PoloOuter(
            protocolVersion = protocolVersion,
            status = status,
            payloadType = payloadType,
            serviceName = serviceName,
            clientName = clientName,
            serverName = serverName,
            options = options,
            configurationEncoding = configurationEncoding,
            configurationRole = configurationRole,
            secret = secret
        )
    }

    // ---- remotemessage.proto (Port 6466) ----

    fun encodeRemoteConfigure(
        code1: Int,
        packageName: String = "atvremote",
        appVersion: String = "1.0.0",
        model: String = "TV360 Bridge",
        vendor: String = "TV360"
    ): ByteArray = encodeProto {
        writeMessage(1) {
            writeVarint32(1, code1)
            writeMessage(2) {
                writeString(1, model)
                writeString(2, vendor)
                writeVarint32(3, 1)
                writeString(4, "1")
                writeString(5, packageName)
                writeString(6, appVersion)
            }
        }
    }

    fun encodeRemoteSetActive(active: Int): ByteArray = encodeProto {
        writeMessage(2) {
            writeVarint32(1, active)
        }
    }

    fun encodeRemotePingResponse(val1: Int): ByteArray = encodeProto {
        writeMessage(9) {
            writeVarint32(1, val1)
        }
    }

    fun encodeRemoteKeyInject(keyCode: Int, direction: Int = KEY_DIRECTION_SHORT): ByteArray = encodeProto {
        writeMessage(10) {
            writeVarint32(1, keyCode)
            writeVarint32(2, direction)
        }
    }

    fun encodeRemoteAppLink(url: String): ByteArray = encodeProto {
        writeMessage(90) {
            writeString(1, url)
        }
    }

    fun decodeRemoteMessage(bytes: ByteArray): TvRemoteEvent =
        decodeRemoteMessageInternal(bytes, depth = 0)

    private fun decodeRemoteMessageInternal(bytes: ByteArray, depth: Int): TvRemoteEvent {
        var event: TvRemoteEvent? = null
        var firstField = 0

        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            if (firstField == 0) firstField = field
            when (field) {
                1 -> reader.readBytesOrSkip(wire)?.let { event = decodeRemoteConfigure(it) }
                2 -> reader.readBytesOrSkip(wire)?.let { event = decodeRemoteSetActive(it) }
                3 -> reader.readBytesOrSkip(wire)?.let { event = decodeRemoteError(it, depth) }
                8 -> reader.readBytesOrSkip(wire)?.let { event = decodeRemotePingRequest(it) }
                9 -> reader.readBytesOrSkip(wire)?.let { event = decodeRemotePingResponse(it) }
                10 -> reader.readBytesOrSkip(wire)?.let { event = decodeRemoteKeyInject(it) }
                40 -> reader.readBytesOrSkip(wire)?.let { event = decodeRemoteStart(it) }
                50 -> reader.readBytesOrSkip(wire)?.let { event = decodeRemoteSetVolumeLevel(it) }
                90 -> reader.readBytesOrSkip(wire)?.let { event = decodeRemoteAppLink(it) }
                else -> reader.skipField(wire)
            }
        }
        return event ?: TvRemoteEvent.Unknown(firstField)
    }

    // ---- Internal submessage encoders/decoders ----

    private inline fun encodeOuterMessage(payloadField: Int, crossinline body: ProtoWriter.() -> Unit): ByteArray =
        encodeProto {
            writeVarint32(1, POLO_PROTOCOL_VERSION)
            writeVarint32(2, POLO_STATUS_OK)
            writeMessage(payloadField) {
                body()
            }
        }

    private fun decodePairingRequest(bytes: ByteArray): Pair<String, String> {
        var serviceName = ""
        var clientName = ""
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            when (field) {
                1 -> reader.readStringOrSkip(wire)?.let { serviceName = it }
                2 -> reader.readStringOrSkip(wire)?.let { clientName = it }
                else -> reader.skipField(wire)
            }
        }
        return serviceName to clientName
    }

    private fun decodePoloOptions(bytes: ByteArray): PoloOptions {
        val inputs = mutableListOf<PoloEncoding>()
        val outputs = mutableListOf<PoloEncoding>()
        var preferredRole = 0
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            when (field) {
                1 -> reader.readBytesOrSkip(wire)?.let { inputs += decodePoloEncoding(it) }
                2 -> reader.readBytesOrSkip(wire)?.let { outputs += decodePoloEncoding(it) }
                3 -> reader.readVarint32OrSkip(wire)?.let { preferredRole = it }
                else -> reader.skipField(wire)
            }
        }
        return PoloOptions(inputs, outputs, preferredRole)
    }

    private fun decodePoloConfiguration(bytes: ByteArray): Pair<PoloEncoding?, Int> {
        var encoding: PoloEncoding? = null
        var clientRole = 0
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            when (field) {
                1 -> reader.readBytesOrSkip(wire)?.let { encoding = decodePoloEncoding(it) }
                2 -> reader.readVarint32OrSkip(wire)?.let { clientRole = it }
                else -> reader.skipField(wire)
            }
        }
        return encoding to clientRole
    }

    private fun decodePoloEncoding(bytes: ByteArray): PoloEncoding {
        var type = 0
        var symbolLength = 0
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            when (field) {
                1 -> reader.readVarint32OrSkip(wire)?.let { type = it }
                2 -> reader.readVarint32OrSkip(wire)?.let { symbolLength = it }
                else -> reader.skipField(wire)
            }
        }
        return PoloEncoding(type, symbolLength)
    }

    private fun decodeSingleStringField(bytes: ByteArray, targetField: Int): String {
        var result = ""
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            if (field == targetField) {
                reader.readStringOrSkip(wire)?.let { result = it }
            } else {
                reader.skipField(wire)
            }
        }
        return result
    }

    private fun decodeSingleBytesField(bytes: ByteArray, targetField: Int): ByteArray? {
        var result: ByteArray? = null
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            if (field == targetField) {
                reader.readBytesOrSkip(wire)?.let { result = it }
            } else {
                reader.skipField(wire)
            }
        }
        return result
    }

    private fun decodeRemoteConfigure(bytes: ByteArray): TvRemoteEvent.RemoteConfigure {
        var code1 = 0
        var model = ""
        var vendor = ""
        var packageName = ""
        var appVersion = ""
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            when (field) {
                1 -> reader.readVarint32OrSkip(wire)?.let { code1 = it }
                2 -> reader.readBytesOrSkip(wire)?.let { infoBytes ->
                    val info = decodeDeviceInfo(infoBytes)
                    model = info[0]
                    vendor = info[1]
                    packageName = info[2]
                    appVersion = info[3]
                }
                else -> reader.skipField(wire)
            }
        }
        return TvRemoteEvent.RemoteConfigure(code1, model, vendor, packageName, appVersion)
    }

    private fun decodeDeviceInfo(bytes: ByteArray): Array<String> {
        var model = ""
        var vendor = ""
        var packageName = ""
        var appVersion = ""
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            when (field) {
                1 -> reader.readStringOrSkip(wire)?.let { model = it }
                2 -> reader.readStringOrSkip(wire)?.let { vendor = it }
                5 -> reader.readStringOrSkip(wire)?.let { packageName = it }
                6 -> reader.readStringOrSkip(wire)?.let { appVersion = it }
                else -> reader.skipField(wire)
            }
        }
        return arrayOf(model, vendor, packageName, appVersion)
    }

    private fun decodeRemoteSetActive(bytes: ByteArray): TvRemoteEvent.RemoteSetActive {
        var active = 0
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            if (field == 1) {
                reader.readVarint32OrSkip(wire)?.let { active = it }
            } else {
                reader.skipField(wire)
            }
        }
        return TvRemoteEvent.RemoteSetActive(active)
    }

    private fun decodeRemoteError(bytes: ByteArray, depth: Int): TvRemoteEvent.RemoteError {
        var value = false
        var nested: TvRemoteEvent? = null
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            when (field) {
                1 -> reader.readVarint32OrSkip(wire)?.let { value = it != 0 }
                2 -> reader.readBytesOrSkip(wire)?.let { sub ->
                    if (depth < MAX_ERROR_NESTING_DEPTH) {
                        nested = decodeRemoteMessageInternal(sub, depth + 1)
                    }
                }
                else -> reader.skipField(wire)
            }
        }
        return TvRemoteEvent.RemoteError(value, nested)
    }

    private fun decodeRemotePingRequest(bytes: ByteArray): TvRemoteEvent.RemotePingRequest {
        var val1 = 0
        var val2 = 0
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            when (field) {
                1 -> reader.readVarint32OrSkip(wire)?.let { val1 = it }
                2 -> reader.readVarint32OrSkip(wire)?.let { val2 = it }
                else -> reader.skipField(wire)
            }
        }
        return TvRemoteEvent.RemotePingRequest(val1, val2)
    }

    private fun decodeRemotePingResponse(bytes: ByteArray): TvRemoteEvent.RemotePingResponse {
        var val1 = 0
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            if (field == 1) {
                reader.readVarint32OrSkip(wire)?.let { val1 = it }
            } else {
                reader.skipField(wire)
            }
        }
        return TvRemoteEvent.RemotePingResponse(val1)
    }

    private fun decodeRemoteKeyInject(bytes: ByteArray): TvRemoteEvent.RemoteKeyInject {
        var keyCode = 0
        var direction = 0
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            when (field) {
                1 -> reader.readVarint32OrSkip(wire)?.let { keyCode = it }
                2 -> reader.readVarint32OrSkip(wire)?.let { direction = it }
                else -> reader.skipField(wire)
            }
        }
        return TvRemoteEvent.RemoteKeyInject(keyCode, direction)
    }

    private fun decodeRemoteStart(bytes: ByteArray): TvRemoteEvent.RemoteStart {
        var started = false
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            if (field == 1) {
                reader.readVarint32OrSkip(wire)?.let { started = it != 0 }
            } else {
                reader.skipField(wire)
            }
        }
        return TvRemoteEvent.RemoteStart(started)
    }

    private fun decodeRemoteSetVolumeLevel(bytes: ByteArray): TvRemoteEvent.RemoteSetVolumeLevel {
        var playerModel = ""
        var volumeMax = 0
        var volumeLevel = 0
        var volumeMuted = false
        val reader = ProtoReader(bytes)
        while (true) {
            val (field, wire) = reader.nextField() ?: break
            when (field) {
                3 -> reader.readStringOrSkip(wire)?.let { playerModel = it }
                6 -> reader.readVarint32OrSkip(wire)?.let { volumeMax = it }
                7 -> reader.readVarint32OrSkip(wire)?.let { volumeLevel = it }
                8 -> reader.readVarint32OrSkip(wire)?.let { volumeMuted = it != 0 }
                else -> reader.skipField(wire)
            }
        }
        return TvRemoteEvent.RemoteSetVolumeLevel(playerModel, volumeMax, volumeLevel, volumeMuted)
    }

    private fun decodeRemoteAppLink(bytes: ByteArray): TvRemoteEvent.RemoteAppLinkLaunchRequest {
        return TvRemoteEvent.RemoteAppLinkLaunchRequest(decodeSingleStringField(bytes, 1))
    }

    // ---- Low-level Protobuf Wire Writer & Reader ----

    private inline fun encodeProto(block: ProtoWriter.() -> Unit): ByteArray =
        ProtoWriter().apply(block).toByteArray()

    private fun writeRawVarint32(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while (true) {
            if ((v and 0x7F.inv()) == 0) {
                out.write(v)
                return
            }
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
    }

    private class ProtoWriter {
        private val out = ByteArrayOutputStream()

        fun writeVarint32(field: Int, value: Int) {
            writeTag(field, WIRE_VARINT)
            if (value >= 0) {
                writeRawVarint32(out, value)
            } else {
                // Protobuf encodes negative int32 as 10-byte two's complement 64-bit varint.
                var v = value.toLong()
                while (true) {
                    if ((v and 0x7FL.inv()) == 0L) {
                        out.write(v.toInt())
                        return
                    }
                    out.write(((v.toInt() and 0x7F) or 0x80))
                    v = v ushr 7
                }
            }
        }

        fun writeString(field: Int, value: String) {
            writeBytes(field, value.toByteArray(Charsets.UTF_8))
        }

        fun writeBytes(field: Int, bytes: ByteArray) {
            writeTag(field, WIRE_LENGTH_DELIMITED)
            writeRawVarint32(out, bytes.size)
            out.write(bytes)
        }

        inline fun writeMessage(field: Int, block: ProtoWriter.() -> Unit) {
            val child = ProtoWriter().apply(block).toByteArray()
            writeBytes(field, child)
        }

        private fun writeTag(field: Int, wireType: Int) {
            writeRawVarint32(out, (field shl 3) or wireType)
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private class ProtoReader(private val buf: ByteArray) {
        private var pos = 0

        fun nextField(): Pair<Int, Int>? {
            if (pos >= buf.size) return null
            val tag = readVarint64()
            val rawField = tag ushr 3
            val wireType = (tag and 0x07L).toInt()
            if (rawField <= 0L || rawField > Int.MAX_VALUE.toLong()) {
                throw IOException("Invalid protobuf field number: $rawField")
            }
            return rawField.toInt() to wireType
        }

        fun readVarint32OrSkip(wireType: Int): Int? {
            if (wireType != WIRE_VARINT) {
                skipField(wireType)
                return null
            }
            return readVarint64().toInt()
        }

        fun readBytesOrSkip(wireType: Int): ByteArray? {
            if (wireType != WIRE_LENGTH_DELIMITED) {
                skipField(wireType)
                return null
            }
            return readLengthDelimited()
        }

        fun readStringOrSkip(wireType: Int): String? {
            val bytes = readBytesOrSkip(wireType) ?: return null
            return String(bytes, Charsets.UTF_8)
        }

        fun skipField(wireType: Int) {
            when (wireType) {
                WIRE_VARINT -> readVarint64()
                WIRE_FIXED64 -> skipBytes(8)
                WIRE_LENGTH_DELIMITED -> readLengthDelimited()
                WIRE_FIXED32 -> skipBytes(4)
                else -> throw IOException("Unsupported or invalid protobuf wire type: $wireType")
            }
        }

        private fun readLengthDelimited(): ByteArray {
            val rawLen = readVarint64()
            if (rawLen < 0L || rawLen > (buf.size - pos).toLong()) {
                throw IOException("Invalid length-delimited field size: $rawLen (remaining=${buf.size - pos})")
            }
            val len = rawLen.toInt()
            val slice = buf.copyOfRange(pos, pos + len)
            pos += len
            return slice
        }

        private fun skipBytes(count: Int) {
            if (count < 0 || count > buf.size - pos) {
                throw EOFException("Truncated fixed-width protobuf field ($count bytes)")
            }
            pos += count
        }

        private fun readVarint64(): Long {
            var result = 0L
            for (idx in 0 until 10) {
                if (pos >= buf.size) {
                    throw EOFException("Truncated protobuf varint")
                }
                val b = buf[pos++].toInt() and 0xFF
                if (idx == 9 && (b and 0xFE) != 0) {
                    throw IOException("Malformed protobuf varint (> 64 bits)")
                }
                result = result or ((b.toLong() and 0x7FL) shl (idx * 7))
                if ((b and 0x80) == 0) {
                    return result
                }
            }
            throw IOException("Malformed protobuf varint (> 10 bytes)")
        }
    }
}
