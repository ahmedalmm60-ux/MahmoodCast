package com.mahmoodos.cast

import android.util.Log
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Minimal SSDP (Simple Service Discovery Protocol) client.
 * Finds UPnP/DLNA MediaRenderer devices on the local network (like the
 * receiver's "DLNA DMR" app) without touching anything proprietary —
 * SSDP/UPnP is a public, standard protocol.
 */

data class DlnaDevice(
    val friendlyName: String,
    val controlUrl: String,
    val serviceType: String
)

object SsdpDiscovery {

    private const val TAG = "SsdpDiscovery"
    private const val SSDP_ADDR = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val SEARCH_TARGET = "urn:schemas-upnp-org:service:AVTransport:1"

    /**
     * Blocking call — run this on a background thread.
     * Sends an SSDP M-SEARCH, waits [timeoutMs] milliseconds and returns
     * every AVTransport-capable renderer it could resolve.
     */
    fun discover(timeoutMs: Int = 4000): List<DlnaDevice> {
        val found = CopyOnWriteArrayList<DlnaDevice>()
        val locations = CopyOnWriteArrayList<String>()

        val socket = DatagramSocket()
        socket.soTimeout = timeoutMs
        socket.broadcast = true

        val searchMessage = "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: $SSDP_ADDR:$SSDP_PORT\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 3\r\n" +
                "ST: $SEARCH_TARGET\r\n\r\n"

        val sendData = searchMessage.toByteArray()
        val sendPacket = DatagramPacket(
            sendData, sendData.size, InetSocketAddress(SSDP_ADDR, SSDP_PORT)
        )

        try {
            // Send the same query a couple of times — UDP can drop packets.
            repeat(2) { socket.send(sendPacket) }

            val buf = ByteArray(2048)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (t: Exception) {
                    break // timeout reached
                }
                val response = String(packet.data, 0, packet.length)
                val location = response.lineSequence()
                    .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
                    ?.substringAfter(":")
                    ?.trim()
                if (location != null && location !in locations) {
                    locations.add(location)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "SSDP search failed", e)
        } finally {
            socket.close()
        }

        for (loc in locations) {
            try {
                val device = fetchDeviceDescription(loc)
                if (device != null) found.add(device)
            } catch (e: Exception) {
                Log.w(TAG, "Could not read description at $loc", e)
            }
        }

        return found
    }

    /**
     * Downloads the device description XML the renderer advertised and
     * extracts its friendly name plus the AVTransport control URL.
     */
    private fun fetchDeviceDescription(locationUrl: String): DlnaDevice? {
        val url = URL(locationUrl)
        val xml = url.openStream().bufferedReader().use { it.readText() }

        val factory = XmlPullParserFactory.newInstance()
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))

        var friendlyName = "Unknown renderer"
        var insideAvTransportService = false
        var controlUrlPath: String? = null
        var currentServiceType: String? = null
        var tag: String?

        var event = parser.eventType
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (event == org.xmlpull.v1.XmlPullParser.START_TAG) {
                tag = parser.name
                when (tag) {
                    "friendlyName" -> friendlyName = parser.nextText()
                    "serviceType" -> {
                        val text = parser.nextText()
                        if (text.contains("AVTransport")) {
                            insideAvTransportService = true
                            currentServiceType = text
                        }
                    }
                    "controlURL" -> {
                        if (insideAvTransportService && controlUrlPath == null) {
                            controlUrlPath = parser.nextText()
                        }
                    }
                }
            }
            event = parser.next()
        }

        if (controlUrlPath == null) return null

        val base = "${url.protocol}://${url.host}:${url.port}"
        val fullControlUrl = if (controlUrlPath.startsWith("http")) {
            controlUrlPath
        } else {
            base + (if (controlUrlPath.startsWith("/")) controlUrlPath else "/$controlUrlPath")
        }

        return DlnaDevice(
            friendlyName = friendlyName,
            controlUrl = fullControlUrl,
            serviceType = currentServiceType ?: SEARCH_TARGET
        )
    }
}
