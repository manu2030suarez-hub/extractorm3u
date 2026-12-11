package com.xuper.inspector

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Experimental packet observer. It reads IPv4 packet headers and clear DNS query names.
 * It does NOT decrypt TLS/HTTPS.
 *
 * SAFETY: this prototype routes traffic into the TUN interface but does not yet forward
 * packets to the network. Do not expose a user-facing Start button until forwarding is
 * implemented, otherwise the selected app's connectivity will be interrupted.
 */
class LocalCaptureVpnService : VpnService() {
    private var tunnel: ParcelFileDescriptor? = null
    private val running = AtomicBoolean(false)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startCapture(intent.getStringExtra(EXTRA_PACKAGE).orEmpty())
            ACTION_STOP -> stopCapture()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(targetPackage: String) {
        if (running.get()) return
        try {
            val builder = Builder().setSession("Xuper Inspector").setMtu(1500)
                .addAddress("10.77.0.1", 32).addRoute("0.0.0.0", 0)
            if (targetPackage.isNotBlank()) builder.addAllowedApplication(targetPackage)
            tunnel = builder.establish()
            if (tunnel == null) {
                CaptureStore.add(this, "ERROR", "Android no permitió establecer la VPN")
                stopSelf()
                return
            }
            running.set(true)
            CaptureStore.active = true
            startForeground(NOTIFICATION_ID, buildNotification())
            CaptureStore.add(this, "INFO", "VPN experimental iniciada; paquete: " +
                targetPackage.ifBlank { "todo el dispositivo" })
            Thread({ readPackets() }, "XuperInspector-PacketReader").start()
        } catch (error: Exception) {
            CaptureStore.add(this, "ERROR", "No se pudo iniciar: " + error.message)
            stopCapture()
        }
    }

    private fun readPackets() {
        val descriptor = tunnel ?: return
        val input = FileInputStream(descriptor.fileDescriptor)
        val buffer = ByteArray(32767)
        try {
            while (running.get()) {
                val count = input.read(buffer)
                if (count > 0) {
                    PacketSummary.describe(buffer, count)?.let { CaptureStore.add(this, it.first, it.second) }
                }
            }
        } catch (error: Exception) {
            if (running.get()) CaptureStore.add(this, "ERROR", "Lectura interrumpida: " + error.message)
        } finally {
            try { input.close() } catch (_: Exception) {}
        }
    }

    private fun stopCapture() {
        running.set(false)
        try { tunnel?.close() } catch (_: Exception) {}
        tunnel = null
        CaptureStore.active = false
        CaptureStore.add(this, "INFO", "Captura detenida")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(): Notification {
        val channelId = "xuper_capture"
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channelId, "Captura local", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stopIntent = PendingIntent.getService(this, 2,
            Intent(this, LocalCaptureVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Xuper Inspector").setContentText("Captura experimental activa")
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Detener", stopIntent).build()
    }

    override fun onRevoke() {
        stopCapture()
        super.onRevoke()
    }

    companion object {
        const val ACTION_START = "com.xuper.inspector.START_CAPTURE"
        const val ACTION_STOP = "com.xuper.inspector.STOP_CAPTURE"
        const val EXTRA_PACKAGE = "target_package"
        private const val NOTIFICATION_ID = 771
    }
}

object PacketSummary {
    fun describe(packet: ByteArray, length: Int): Pair<String, String>? {
        if (length < 20) return null
        val version = (packet[0].toInt() ushr 4) and 15
        if (version != 4) return "PACKET" to ("Paquete IPv" + version + " (" + length + " bytes); IPv6 pendiente")
        val header = (packet[0].toInt() and 15) * 4
        if (header < 20 || length < header) return null
        val protocol = packet[9].toInt() and 255
        val source = (0..3).joinToString(".") { (packet[12 + it].toInt() and 255).toString() }
        val destination = (0..3).joinToString(".") { (packet[16 + it].toInt() and 255).toString() }
        val protocolName = when (protocol) { 6 -> "TCP"; 17 -> "UDP"; 1 -> "ICMP"; else -> "IP" }
        var sourcePort = 0
        var destinationPort = 0
        if ((protocol == 6 || protocol == 17) && length >= header + 4) {
            sourcePort = ((packet[header].toInt() and 255) shl 8) or (packet[header + 1].toInt() and 255)
            destinationPort = ((packet[header + 2].toInt() and 255) shl 8) or (packet[header + 3].toInt() and 255)
        }
        val summary = "$protocolName $source:$sourcePort → $destination:$destinationPort · $length bytes"
        if (protocol == 17 && (sourcePort == 53 || destinationPort == 53)) {
            DnsParser.queryName(packet, header + 8, length)?.let {
                return "DNS" to "$summary · consulta $it"
            }
        }
        return protocolName to summary
    }
}

object DnsParser {
    fun queryName(packet: ByteArray, start: Int, length: Int): String? {
        if (start + 12 >= length) return null
        var offset = start + 12
        val labels = mutableListOf<String>()
        while (offset < length) {
            val size = packet[offset++].toInt() and 255
            if (size == 0) break
            if ((size and 192) != 0 || offset + size > length) return null
            labels.add(String(packet, offset, size, Charsets.US_ASCII))
            offset += size
            if (labels.size > 20) return null
        }
        return labels.joinToString(".").takeIf { it.isNotBlank() }
    }
}

object CaptureStore {
    @Volatile var active = false
    private const val LOG = "capture-log.jsonl"

    @Synchronized fun add(context: android.content.Context, type: String, detail: String) {
        val escaped = detail.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")
        val line = "{\"time\":" + System.currentTimeMillis() + ",\"type\":\"" + type +
            "\",\"detail\":\"" + escaped + "\"}\n"
        try {
            FileOutputStream(File(context.filesDir, LOG), true).bufferedWriter().use { it.write(line) }
        } catch (_: Exception) {}
    }

    fun read(context: android.content.Context): String =
        try { File(context.filesDir, LOG).takeIf { it.exists() }?.readText().orEmpty() }
        catch (_: Exception) {}

    @Synchronized fun clear(context: android.content.Context) {
        File(context.filesDir, LOG).delete()
    }
}
