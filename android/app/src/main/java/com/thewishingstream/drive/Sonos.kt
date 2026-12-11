package com.thewishingstream.drive

import android.content.Context
import android.net.wifi.WifiManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder

// The Sonos at home (Stewart, 10 Dec 2026: "turn on Sonos via Spotify when I
// am in the house", automatically). "At home" means a Sonos answers on the
// WiFi the phone is on, so no location permission is needed.
//  - Playing goes through Spotify Connect (the Web API, already signed in for
//    searching): the speaker has to show in Spotify's device list, which it
//    does once Spotify has played on it.
//  - Pause, resume, next and previous go to the speaker itself on the home
//    network (UPnP), which works whatever it is playing; Spotify Connect is
//    tried if that fails.
object Sonos {
    data class Speaker(val ip: String, val room: String)

    @Volatile private var found: Pair<Long, List<Speaker>>? = null
    @Volatile var playingOn: Speaker? = null   // where the last "play" went

    // Speakers on this WiFi, kept for two minutes. Blocking (up to ~1.5 s).
    fun speakers(ctx: Context): List<Speaker> {
        // Not on WiFi (in the car): no Sonos, and no time spent looking.
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val onWifi = cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        if (!onWifi) return emptyList()
        found?.let { (at, list) -> if (System.currentTimeMillis() - at < 120_000) return list }
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("murmur-sonos").apply { setReferenceCounted(false); acquire() }
        val ips = linkedSetOf<String>()
        try {
            DatagramSocket().use { s ->
                s.soTimeout = 1200
                val ask = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\n" +
                    "ST: urn:schemas-upnp-org:device:ZonePlayer:1\r\n\r\n").toByteArray()
                repeat(2) { s.send(DatagramPacket(ask, ask.size, InetAddress.getByName("239.255.255.250"), 1900)) }
                val buf = ByteArray(2048)
                val until = System.currentTimeMillis() + 1300
                while (System.currentTimeMillis() < until) {
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (e: SocketTimeoutException) { break }
                    if (String(p.data, 0, p.length).contains("Sonos", ignoreCase = true)) ips.add(p.address.hostAddress ?: continue)
                }
            }
        } catch (e: Exception) {
            android.util.Log.d("DriveMode", "sonos search failed: ${e.message}")
        } finally { runCatching { lock.release() } }
        val list = ips.mapNotNull { ip ->
            runCatching {
                val xml = get("http://$ip:1400/xml/device_description.xml")
                val room = Regex("<roomName>([^<]*)</roomName>").find(xml)?.groupValues?.get(1) ?: "Sonos"
                Speaker(ip, room)
            }.getOrNull()
        }.distinctBy { it.room }
        found = System.currentTimeMillis() to list
        android.util.Log.d("DriveMode", "sonos found: $list")
        return list
    }

    // Which speaker: the one he named, else the Kitchen (Stewart, 11 Dec
    // 2026: "it would just play on my kitchen speaker"), else the first.
    // None found (away, or the speakers are off): the phone plays it.
    fun pick(list: List<Speaker>, named: String): Speaker? =
        list.firstOrNull { named.isNotBlank() && !named.equals("sonos", true) && (it.room.contains(named, true) || named.contains(it.room, true)) }
            ?: list.firstOrNull { it.room.contains("kitchen", true) } ?: list.firstOrNull()

    // Plays a Spotify uri on the speaker through Spotify Connect.
    fun play(ctx: Context, sp: Speaker, uri: String) {
        val token = Spotify.access(ctx)
        val devices = JSONObject(api("GET", "https://api.spotify.com/v1/me/player/devices", token)).optJSONArray("devices") ?: JSONArray()
        var id: String? = null
        val names = mutableListOf<String>()
        for (i in 0 until devices.length()) {
            val d = devices.getJSONObject(i); names.add(d.optString("name"))
            if (d.optString("name").equals(sp.room, true) || d.optString("name").contains(sp.room, true)) { id = d.optString("id"); break }
        }
        if (id == null) throw Exception("the ${sp.room} speaker isn't in Spotify's device list (it has ${names.ifEmpty { listOf("nothing") }}); play something on it once from the Spotify app")
        val body = if (uri.startsWith("spotify:track:")) JSONObject().put("uris", JSONArray().put(uri)) else JSONObject().put("context_uri", uri)
        api("PUT", "https://api.spotify.com/v1/me/player/play?device_id=" + URLEncoder.encode(id, "UTF-8"), token, body.toString())
        playingOn = sp
    }

    // pause / resume / next / previous on the speaker.
    fun command(ctx: Context, sp: Speaker, command: String) {
        val action = when (command) { "pause" -> "Pause"; "resume", "play" -> "Play"; "next" -> "Next"; "previous" -> "Previous"; else -> return }
        try {
            soap(sp.ip, action)
        } catch (e: Exception) {
            val token = Spotify.access(ctx)
            when (command) {
                "pause" -> api("PUT", "https://api.spotify.com/v1/me/player/pause", token, "")
                "resume", "play" -> api("PUT", "https://api.spotify.com/v1/me/player/play", token, "")
                "next" -> api("POST", "https://api.spotify.com/v1/me/player/next", token, "")
                "previous" -> api("POST", "https://api.spotify.com/v1/me/player/previous", token, "")
            }
        }
    }

    private fun soap(ip: String, action: String) {
        val extra = if (action == "Play") "<Speed>1</Speed>" else ""
        val c = URL("http://$ip:1400/MediaRenderer/AVTransport/Control").openConnection() as HttpURLConnection
        c.connectTimeout = 3000; c.readTimeout = 4000; c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        c.setRequestProperty("SOAPACTION", "\"urn:schemas-upnp-org:service:AVTransport:1#$action\"")
        c.outputStream.use {
            it.write(("<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body><u:$action xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID>$extra</u:$action></s:Body></s:Envelope>").toByteArray())
        }
        if (c.responseCode >= 400) throw Exception("Sonos $action ${c.responseCode}")
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 2000; c.readTimeout = 3000
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun api(method: String, url: String, token: String, body: String? = null): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5000; c.readTimeout = 8000; c.requestMethod = method
        c.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write(body.toByteArray()) } }
        val code = c.responseCode
        val text = runCatching { (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: "" }.getOrDefault("")
        if (code >= 400) throw Exception("Spotify $code ${text.take(160)}")
        return text.ifBlank { "{}" }
    }
}
