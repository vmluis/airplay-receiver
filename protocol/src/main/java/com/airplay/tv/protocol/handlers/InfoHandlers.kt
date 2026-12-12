package com.airplay.tv.protocol.handlers

import com.airplay.tv.core.AirPlayConstants
import com.airplay.tv.core.Logs
import com.airplay.tv.network.http.HttpRequest
import com.airplay.tv.network.http.HttpResponse
import com.airplay.tv.protocol.Plists
import com.airplay.tv.protocol.ReceiverInfo
import com.dd.plist.NSDictionary

/**
 * GET /info and GET /server-info.
 *
 * AirPlay 2 senders first issue a GET /info whose body is a binary plist with
 * qualifier = [txtAirPlay]; the receiver answers with the raw mDNS TXT record data so the
 * sender can verify that the Bonjour advertisement matches the device it connected to.
 * The second GET /info (no body) receives the complete capability plist.
 */
class InfoHandlers(private val infoProvider: () -> ReceiverInfo) {

    /** Always the latest capabilities, so runtime settings changes are visible on the next /info. */
    private val info: ReceiverInfo get() = infoProvider()


    fun handleInfo(request: HttpRequest): HttpResponse {
        val qualifier = parseQualifier(request)
        if (qualifier != null) {
            val response = NSDictionary()
            when (qualifier) {
                "txtAirPlay" -> response.put("txtAirPlay", Plists.data(info.airplayTxtRecord))
                "txtRAOP" -> response.put("txtRAOP", Plists.data(info.raopTxtRecord))
                else -> {
                    Logs.w("AirPlay", "GET /info with unknown qualifier '$qualifier'")
                    return HttpResponse.empty(400, "Bad Request")
                }
            }
            return HttpResponse.bytes(
                Plists.writeBinary(response),
                HttpResponse.CT_BINARY_PLIST,
            )
        }
        return HttpResponse.bytes(
            Plists.writeBinary(buildFullInfoPlist()),
            HttpResponse.CT_BINARY_PLIST,
        )
    }

    fun handleServerInfo(): HttpResponse {
        val response = NSDictionary()
        response.put("features", Plists.int(AirPlayConstants.SERVER_INFO_FEATURES.toLong()))
        response.put("macAddress", Plists.string(info.identity.deviceId))
        response.put("model", Plists.string(AirPlayConstants.DEVICE_MODEL))
        response.put("osBuildVersion", Plists.string("12B435"))
        response.put("protovers", Plists.string("1.0"))
        response.put("srcvers", Plists.string(AirPlayConstants.SOURCE_VERSION))
        response.put("vv", Plists.int(AirPlayConstants.AIRPLAY_VV.toLong()))
        response.put("deviceid", Plists.string(info.identity.deviceId))
        return HttpResponse.bytes(
            Plists.writeBinary(response),
            HttpResponse.CT_BINARY_PLIST,
        )
    }

    private fun buildFullInfoPlist(): NSDictionary {
        val root = NSDictionary()
        root.put("deviceID", Plists.string(info.identity.deviceId))
        root.put("macAddress", Plists.string(info.identity.deviceId))
        root.put("pk", Plists.data(info.identity.pkBytes))
        root.put("features", Plists.int(AirPlayConstants.FEATURES))
        root.put("name", Plists.string(info.identity.normalizedName()))
        root.put("pi", Plists.string(AirPlayConstants.PAIRING_IDENTITY))
        root.put("vv", Plists.int(AirPlayConstants.AIRPLAY_VV.toLong()))
        root.put("statusFlags", Plists.int(68))
        root.put("keepAliveLowPower", Plists.bool(true))
        root.put("sourceVersion", Plists.string(AirPlayConstants.SOURCE_VERSION))
        root.put("keepAliveSendStatsAsBody", Plists.bool(true))
        root.put("model", Plists.string(AirPlayConstants.DEVICE_MODEL))
        root.put("protocolVersion", Plists.string("1.1"))

        if (info.audioEnabled) {
            root.put("initialVolume", Plists.real(0.0))
            root.put("audioLatencies", buildAudioLatencies())
            root.put("audioFormats", buildAudioFormats())
        }
        root.put("displays", buildDisplays())
        return root
    }

    private fun buildAudioLatencies() = Plists.array(listOf(
        Plists.dict(
            "type" to Plists.int(100),
            "audioType" to Plists.string("default"),
            "inputLatencyMicros" to Plists.int(0),
            "outputLatencyMicros" to Plists.int(0),
        ),
        Plists.dict(
            "type" to Plists.int(101),
            "audioType" to Plists.string("default"),
            "inputLatencyMicros" to Plists.int(0),
            "outputLatencyMicros" to Plists.int(0),
        ),
    ))

    private fun buildAudioFormats() = Plists.array(listOf(
        Plists.dict(
            "type" to Plists.int(100),
            "audioInputFormats" to Plists.int(0x3fffffcL),
            "audioOutputFormats" to Plists.int(0x3fffffcL),
        ),
        Plists.dict(
            "type" to Plists.int(101),
            "audioInputFormats" to Plists.int(0x3fffffcL),
            "audioOutputFormats" to Plists.int(0x3fffffcL),
        ),
    ))

    private fun buildDisplays() = Plists.array(listOf(
        Plists.dict(
            "uuid" to Plists.string("e0ff8a27-6738-3d56-8a16-cc53aacee925"),
            "widthPhysical" to Plists.int(0),
            "heightPhysical" to Plists.int(0),
            "width" to Plists.int(info.displayWidth.toLong()),
            "height" to Plists.int(info.displayHeight.toLong()),
            "widthPixels" to Plists.int(info.displayWidth.toLong()),
            "heightPixels" to Plists.int(info.displayHeight.toLong()),
            "rotation" to Plists.bool(false),
            "refreshRate" to Plists.real(if (info.refreshRateHz > 1.0) 1.0 / info.refreshRateHz else info.refreshRateHz),
            "maxFPS" to Plists.int(info.maxFps.toLong()),
            "overscanned" to Plists.bool(false),
            "features" to Plists.int(14),
        ),
    ))

    private fun parseQualifier(request: HttpRequest): String? {
        if (request.body.isEmpty()) return null
        val dict = Plists.parseDictionary(request.body) ?: return null
        val qualifier = Plists.getArray(dict, "qualifier") ?: return null
        val first = qualifier.getArray().firstOrNull() as? com.dd.plist.NSString ?: return null
        return first.content
    }
}
