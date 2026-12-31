package ai.openbot.satellite.feature.openbot

import ai.openbot.satellite.core.contracts.GatewayAgendaItemPayload
import ai.openbot.satellite.core.contracts.GatewayForecastSlot
import ai.openbot.satellite.core.contracts.GatewayInboundEvent
import ai.openbot.satellite.core.contracts.GatewayPinboardPayload
import ai.openbot.satellite.core.contracts.GatewayWeatherPayload
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

data class GatewayEnvelope(
    val v: Int = 1,
    val id: String,
    val seq: Long,
    val corrId: String,
    val ts: String,
    val deviceId: String,
    val type: String,
    val payload: JsonObject = buildJsonObject { }
)

data class DecodedBinaryAudioFrame(
    val corrIdHeader: String,
    val pcm16Le: ByteArray
)

/**
 * Reflection-free, R8-friendly codec for OpenBot Gateway WebSocket v1 JSON envelopes
 * and binary PCM frames (`16-byte corr_id` header + raw 16 kHz PCM16 mono bytes).
 */
object GatewayEnvelopeCodec {
    private val json = Json { ignoreUnknownKeys = true }
    const val BINARY_HEADER_BYTES = 16

    fun encode(
        type: String,
        deviceId: String,
        seq: Long,
        corrId: String = newId(),
        payload: JsonObject = buildJsonObject { },
        id: String = newId(),
        ts: String = Instant.now().toString()
    ): String {
        val obj = buildJsonObject {
            put("v", 1)
            put("id", id)
            put("seq", seq)
            put("corr_id", corrId)
            put("ts", ts)
            put("device_id", deviceId)
            put("type", type)
            put("payload", payload)
        }
        return obj.toString()
    }

    fun decode(raw: String): GatewayEnvelope? = runCatching {
        val root = json.parseToJsonElement(raw).jsonObject
        val type = root["type"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val payloadObj = root["payload"]?.let { elem ->
            elem as? JsonObject ?: buildJsonObject { }
        } ?: buildJsonObject { }
        GatewayEnvelope(
            v = root["v"]?.jsonPrimitive?.intOrNull ?: 1,
            id = root["id"]?.jsonPrimitive?.contentOrNull ?: "",
            seq = root["seq"]?.jsonPrimitive?.longOrNull ?: 0L,
            corrId = root["corr_id"]?.jsonPrimitive?.contentOrNull ?: "",
            ts = root["ts"]?.jsonPrimitive?.contentOrNull ?: "",
            deviceId = root["device_id"]?.jsonPrimitive?.contentOrNull ?: "",
            type = type,
            payload = payloadObj
        )
    }.getOrNull()

    fun encodeBinaryAudioFrame(corrId: String, pcm16Le: ByteArray): ByteArray {
        val header = ByteArray(BINARY_HEADER_BYTES) { '0'.code.toByte() }
        val normalized = corrId.replace("-", "").take(BINARY_HEADER_BYTES).toByteArray(Charsets.US_ASCII)
        System.arraycopy(normalized, 0, header, 0, normalized.size)
        val out = ByteArray(BINARY_HEADER_BYTES + pcm16Le.size)
        System.arraycopy(header, 0, out, 0, BINARY_HEADER_BYTES)
        System.arraycopy(pcm16Le, 0, out, BINARY_HEADER_BYTES, pcm16Le.size)
        return out
    }

    fun decodeBinaryAudioFrame(frame: ByteArray): DecodedBinaryAudioFrame? {
        if (frame.size < BINARY_HEADER_BYTES) return null
        val header = String(frame, 0, BINARY_HEADER_BYTES, Charsets.US_ASCII)
        val pcm = frame.copyOfRange(BINARY_HEADER_BYTES, frame.size)
        return DecodedBinaryAudioFrame(header, pcm)
    }

    fun parseInboundEvent(env: GatewayEnvelope): GatewayInboundEvent? = when (env.type) {
        "announce", "ask" -> {
            val text = env.payload.str("text") ?: env.payload.str("message") ?: return null
            GatewayInboundEvent.Announce(
                corrId = env.corrId.ifBlank { newId() },
                text = text,
                title = env.payload.str("title"),
                openMicForReply = env.type == "ask" || (env.payload.bool("open_mic") == true)
            )
        }
        "cancel" -> GatewayInboundEvent.CancelTurn(corrId = env.corrId.ifBlank { null })
        "widget.push" -> parseWidgetPush(env.payload)
        else -> null
    }

    private fun parseWidgetPush(payload: JsonObject): GatewayInboundEvent.WidgetPush? {
        val weather = (payload["weather"] as? JsonObject)?.let { w ->
            val loc = w.str("location") ?: "Local"
            val temp = w.int("temp_c") ?: w.int("current_temp_c") ?: return@let null
            val cond = w.str("condition") ?: "Clear"
            val forecast = runCatching {
                w["forecast"]?.jsonArray?.mapNotNull { elem ->
                    val obj = elem as? JsonObject ?: return@mapNotNull null
                    val time = obj.str("time") ?: return@mapNotNull null
                    val fTemp = obj.int("temp_c") ?: return@mapNotNull null
                    GatewayForecastSlot(
                        timeLabel = time,
                        tempCelsius = fTemp,
                        iconName = obj.str("icon") ?: "PARTLY_CLOUDY"
                    )
                }.orEmpty()
            }.getOrDefault(emptyList())
            GatewayWeatherPayload(
                location = loc,
                currentTempCelsius = temp,
                conditionLabel = cond,
                highCelsius = w.int("high_c"),
                lowCelsius = w.int("low_c"),
                iconName = w.str("icon") ?: "PARTLY_CLOUDY",
                forecast = forecast
            )
        }

        val agenda = runCatching {
            payload["agenda"]?.jsonArray?.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val time = obj.str("time") ?: return@mapNotNull null
                val title = obj.str("title") ?: return@mapNotNull null
                GatewayAgendaItemPayload(
                    timeLabel = time,
                    title = title,
                    relativeLabel = obj.str("relative") ?: ""
                )
            }
        }.getOrNull()

        val pinboard = (payload["pinboard"] as? JsonObject)?.let { p ->
            val body = p.str("body") ?: return@let null
            GatewayPinboardPayload(
                slotId = p.str("slot_id"),
                title = p.str("title") ?: "PINBOARD",
                badge = p.str("badge") ?: "Gateway",
                body = body,
                accentBorder = p.bool("accent_border") ?: false
            )
        }

        if (weather == null && agenda == null && pinboard == null) {
            return null
        }
        return GatewayInboundEvent.WidgetPush(
            weather = weather,
            agenda = agenda,
            pinboard = pinboard
        )
    }

    fun newId(): String = UUID.randomUUID().toString()

    internal fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    internal fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    internal fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
