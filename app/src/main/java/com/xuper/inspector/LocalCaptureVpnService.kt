package com.xuper.inspector

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * DNS-only capture: only traffic to the private DNS endpoint enters this VPN.
 * All other app traffic stays on Android's ordinary network path.
 * DNS is relayed to the device's existing resolver using a socket protected from this VPN.
 * TLS/HTTPS and DNS-over-HTTPS payloads are not decrypted or inspected.
 */
class LocalCaptureVpnService : VpnService() {
    private var tunnel: ParcelFileDescriptor? = null
    private val running = AtomicBoolean(false)
    private var upstreamDns: InetAddress? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val target = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_PACKAGE, target).apply()
                startForeground(NOTIFICATION_ID, buildNotification())
                startCapture(target)
            }
            ACTION_STOP -> stopCapture()
            else -> {
                // Android may recreate a sticky foreground service after reclaiming its process.
                startForeground(NOTIFICATION_ID, buildNotification())
                startCapture(getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_PACKAGE, "").orEmpty())
            }
        }
        return START_STICKY
    }

    private fun startCapture(targetPackage: String) {
        if (running.get()) return
        CaptureStore.setActive(this, false)
        try {
            val connectivity = getSystemService(ConnectivityManager::class.java)
            val network = connectivity.activeNetwork
            val capabilities = network?.let { connectivity.getNetworkCapabilities(it) }
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                CaptureStore.add(this, "ERROR", "Hay otra VPN activa. Desconéctala antes de iniciar Xuper Inspector")
                stopSelf()
                return
            }
            val linkProperties = network?.let { connectivity.getLinkProperties(it) }
            if (linkProperties == null || linkProperties.dnsServers.isEmpty()) {
                CaptureStore.add(this, "ERROR", "No se pudo detectar el DNS actual del dispositivo")
                stopSelf()
                return
            }
            if (linkProperties.isPrivateDnsActive) {
                CaptureStore.add(this, "ERROR", "DNS privado/DoT activo. Se canceló la captura para no alterar esa protección")
                stopSelf()
                return
            }
            upstreamDns = linkProperties.dnsServers.firstOrNull()
            if (upstreamDns == null) {
                CaptureStore.add(this, "ERROR", "No hay un DNS ascendente disponible")
                stopSelf()
                return
            }
            val builder = Builder()
                .setSession("Xuper Inspector - DNS")
                .setMtu(1500)
                .addAddress(VPN_ADDRESS, 30)
                .addRoute(DNS_VPN_ADDRESS, 32)
                .addDnsServer(DNS_VPN_ADDRESS)
            if (targetPackage.isNotBlank()) {
                packageManager.getApplicationInfo(targetPackage, 0)
                builder.addAllowedApplication(targetPackage)
            }
            tunnel = builder.establish()
            if (tunnel == null) {
                CaptureStore.add(this, "ERROR", "Android no permitió establecer la captura DNS")
                stopSelf()
                return
            }
            running.set(true)
            CaptureStore.setActive(this, true)
            CaptureStore.add(this, "INFO", "Captura DNS iniciada en segundo plano. Aplicación: " +
                targetPackage.ifBlank { "todas las aplicaciones" })
            Thread({ readDnsPackets() }, "XuperInspector-DNS").start()
        } catch (error: Exception) {
            CaptureStore.add(this, "ERROR", "No se pudo iniciar: " + error.message)
            stopCapture()
        }
    }

    private fun readDnsPackets() {
        val descriptor = tunnel ?: return
        val input = FileInputStream(descriptor.fileDescriptor)
        val output = FileOutputStream(descriptor.fileDescriptor)
        val buffer = ByteArray(32767)
        try {
            while (running.get()) {
                val count = input.read(buffer)
                if (count <= 0) continue
                val query = DnsPacket.parseQuery(buffer, count) ?: continue
                val response = relayDns(query)
                if (response != null && running.get()) {
                    output.write(response)
                    output.flush()
                    CaptureStore.add(this, "DNS", "Consulta " + DnsPacket.queryName(query.payload) +
                        " · " + query.payload.size + " bytes")
                } else {
                    CaptureStore.add(this, "ERROR", "Sin respuesta DNS para " + DnsPacket.queryName(query.payload))
                }
            }
        } catch (error: Exception) {
            if (running.get()) CaptureStore.add(this, "ERROR", "Captura DNS interrumpida: " + error.message)
        } finally {
            try { input.close() } catch (_: Exception) {}
        }
    }

    private fun relayDns(query: DnsPacket.Query): ByteArray? {
        val socket = DatagramSocket(null)
        try {
            if (!protect(socket)) {
                CaptureStore.add(this, "ERROR", "No se pudo proteger el socket DNS contra el bucle VPN")
                return null
            }
            socket.bind(InetSocketAddress(0))
            socket.soTimeout = 3500
            val upstream = upstreamDns ?: return null
            socket.send(DatagramPacket(query.payload, query.payload.size, upstream, 53))
            val data = ByteArray(4096)
            val packet = DatagramPacket(data, data.size)
            socket.receive(packet)
            val dnsResponse = packet.data.copyOf(packet.length)
            return DnsPacket.buildIpv4UdpResponse(query, dnsResponse)
        } finally {
            socket.close()
        }
    }

    private fun stopCapture() {
        running.set(false)
        try { tunnel?.close() } catch (_: Exception) {}
        tunnel = null
        CaptureStore.setActive(this, false)
        CaptureStore.add(this, "INFO", "Captura detenida")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(): Notification {
        val channelId = "xuper_capture"
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channelId, "Captura DNS local", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stopIntent = PendingIntent.getService(
            this, 2, Intent(this, LocalCaptureVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Xuper Inspector")
            .setContentText("Captura DNS local activa")
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Detener", stopIntent)
            .build()
    }

    override fun onRevoke() {
        stopCapture()
        super.onRevoke()
    }

    override fun onDestroy() {
        running.set(false)
        try { tunnel?.close() } catch (_: Exception) {}
        tunnel = null
        CaptureStore.setActive(this, false)
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.xuper.inspector.START_CAPTURE"
        const val ACTION_STOP = "com.xuper.inspector.STOP_CAPTURE"
        const val EXTRA_PACKAGE = "target_package"
        private const val NOTIFICATION_ID = 771
        private const val PREFS = "capture_service"
        private const val KEY_PACKAGE = "target_package"
        private const val VPN_ADDRESS = "10.77.0.1"
        private const val DNS_VPN_ADDRESS = "10.77.0.2"
    }
}

object DnsPacket {
    data class Query(val sourceIp: ByteArray, val destinationIp: ByteArray, val sourcePort: Int, val payload: ByteArray)

    fun parseQuery(packet: ByteArray, length: Int): Query? {
        if (length < 28 || ((packet[0].toInt() ushr 4) and 15) != 4) return null
        val ipHeaderLength = (packet[0].toInt() and 15) * 4
        if (ipHeaderLength < 20 || length < ipHeaderLength + 8) return null
        if ((packet[9].toInt() and 255) != 17) return null
        val fragment = (((packet[6].toInt() and 255) shl 8) or (packet[7].toInt() and 255)) and 0x1FFF
        if (fragment != 0) return null
        val destination = packet.copyOfRange(16, 20)
        if (!destination.contentEquals(byteArrayOf(10, 77, 0, 2))) return null
        val udpOffset = ipHeaderLength
        if (u16(packet, udpOffset + 2) != 53) return null
        val udpLength = u16(packet, udpOffset + 4)
        if (udpLength < 20 || udpOffset + udpLength > length) return null
        val payload = packet.copyOfRange(udpOffset + 8, udpOffset + udpLength)
        if (payload.size < 12) return null
        return Query(packet.copyOfRange(12, 16), destination, u16(packet, udpOffset), payload)
    }

    fun queryName(dns: ByteArray): String {
        if (dns.size < 13) return "(consulta DNS)"
        var offset = 12
        val labels = mutableListOf<String>()
        while (offset < dns.size) {
            val size = dns[offset++].toInt() and 255
            if (size == 0) break
            if ((size and 192) != 0 || offset + size > dns.size) return "(consulta DNS)"
            labels.add(String(dns, offset, size, Charsets.US_ASCII))
            offset += size
            if (labels.size > 20) return "(consulta DNS)"
        }
        return labels.joinToString(".").ifBlank { "(consulta DNS)" }
    }

    fun buildIpv4UdpResponse(query: Query, dnsResponse: ByteArray): ByteArray {
        val udpLength = 8 + dnsResponse.size
        val result = ByteArray(20 + udpLength)
        result[0] = 0x45
        result[1] = 0
        put16(result, 2, result.size)
        put16(result, 4, 0)
        put16(result, 6, 0x4000)
        result[8] = 64
        result[9] = 17
        query.destinationIp.copyInto(result, 12)
        query.sourceIp.copyInto(result, 16)
        put16(result, 10, checksum(result, 0, 20))
        put16(result, 20, 53)
        put16(result, 22, query.sourcePort)
        put16(result, 24, udpLength)
        put16(result, 26, 0)
        dnsResponse.copyInto(result, 28)
        return result
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 255) shl 8) or (data[offset + 1].toInt() and 255)

    private fun put16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value ushr 8).toByte()
        data[offset + 1] = value.toByte()
    }

    private fun checksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        while (i < offset + length) {
            val high = (data[i].toInt() and 255) shl 8
            val low = if (i + 1 < offset + length) data[i + 1].toInt() and 255 else 0
            sum += (high or low).toLong()
            i += 2
        }
        while ((sum ushr 16) != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv().toInt() and 0xFFFF
    }
}

object CaptureStore {
    @Volatile var active = false
        private set
    private const val LOG = "capture-log.jsonl"
    private const val PREFS = "capture_state"
    private const val KEY_ACTIVE = "active"

    fun setActive(context: android.content.Context, value: Boolean) {
        active = value
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ACTIVE, value).apply()
    }

    fun isActive(context: android.content.Context): Boolean =
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            .getBoolean(KEY_ACTIVE, active)

    @Synchronized fun add(context: android.content.Context, type: String, detail: String) {
        val escaped = detail.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")
        val line = "{\"time\":" + System.currentTimeMillis() +
            ",\"type\":\"" + type + "\",\"detail\":\"" + escaped + "\"}\n"
        try { FileOutputStream(File(context.filesDir, LOG), true).bufferedWriter().use { it.write(line) } }
        catch (_: Exception) {}
    }

    fun read(context: android.content.Context): String =
        try { File(context.filesDir, LOG).takeIf { it.exists() }?.readText().orEmpty() }
        catch (_: Exception) { "" }

    fun asJson(context: android.content.Context): String {
        val result = JSONArray()
        read(context).lineSequence().filter { it.isNotBlank() }.forEach { line ->
            try { result.put(JSONObject(line)) } catch (_: Exception) {}
        }
        return result.toString(2)
    }

    fun asCsv(context: android.content.Context): String {
        fun cell(value: String) = "\"" + value.replace("\"", "\"\"") + "\""
        val rows = mutableListOf("time,type,detail")
        read(context).lineSequence().filter { it.isNotBlank() }.forEach { line ->
            try {
                val item = JSONObject(line)
                rows.add(listOf(
                    cell(item.opt("time")?.toString().orEmpty()),
                    cell(item.optString("type")),
                    cell(item.optString("detail"))
                ).joinToString(","))
            } catch (_: Exception) {}
        }
        return rows.joinToString("\n")
    }

    fun asText(context: android.content.Context): String =
        read(context).lineSequence().filter { it.isNotBlank() }.mapNotNull { line ->
            try {
                val item = JSONObject(line)
                item.opt("time").toString() + " - " + item.optString("type") + ": " + item.optString("detail")
            } catch (_: Exception) { null }
        }.joinToString("\n")

    @Synchronized fun clear(context: android.content.Context) { File(context.filesDir, LOG).delete() }
}
