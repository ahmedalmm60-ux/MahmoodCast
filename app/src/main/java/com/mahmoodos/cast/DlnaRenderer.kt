package com.mahmoodos.cast

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sends standard UPnP AVTransport SOAP commands to a discovered renderer.
 * This is the public, documented UPnP/DLNA control protocol — the same
 * thing any DLNA caster app (BubbleUPnP, etc.) speaks. Nothing here talks
 * to the receiver's internal/encrypted firmware in any way.
 */
object DlnaRenderer {

    private const val TAG = "DlnaRenderer"

    fun setAvTransportUri(device: DlnaDevice, mediaUrl: String, instanceId: Int = 0): Boolean {
        val action = "SetAVTransportURI"
        val body = """
            <u:$action xmlns:u="${device.serviceType}">
                <InstanceID>$instanceId</InstanceID>
                <CurrentURI>$mediaUrl</CurrentURI>
                <CurrentURIMetaData></CurrentURIMetaData>
            </u:$action>
        """.trimIndent()
        return sendSoap(device, action, body)
    }

    fun play(device: DlnaDevice, instanceId: Int = 0): Boolean {
        val action = "Play"
        val body = """
            <u:$action xmlns:u="${device.serviceType}">
                <InstanceID>$instanceId</InstanceID>
                <Speed>1</Speed>
            </u:$action>
        """.trimIndent()
        return sendSoap(device, action, body)
    }

    fun stop(device: DlnaDevice, instanceId: Int = 0): Boolean {
        val action = "Stop"
        val body = """
            <u:$action xmlns:u="${device.serviceType}">
                <InstanceID>$instanceId</InstanceID>
            </u:$action>
        """.trimIndent()
        return sendSoap(device, action, body)
    }

    private fun sendSoap(device: DlnaDevice, action: String, actionBody: String): Boolean {
        val envelope = """<?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"
                        s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
                <s:Body>
                    $actionBody
                </s:Body>
            </s:Envelope>""".trimIndent()

        return try {
            val url = URL(device.controlUrl)
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            conn.setRequestProperty("SOAPACTION", "\"${device.serviceType}#$action\"")
            conn.connectTimeout = 5000
            conn.readTimeout = 5000

            conn.outputStream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            Log.i(TAG, "$action -> HTTP $code")
            conn.disconnect()
            code in 200..299
        } catch (e: Exception) {
            Log.e(TAG, "SOAP action $action failed", e)
            false
        }
    }
}
