package com.xuper.inspector

import android.content.Context
import android.content.ContentValues
import android.os.Environment
import android.provider.MediaStore
import android.net.Uri
import android.content.Intent
import android.security.KeyChain
import android.util.Base64
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory

/**
 * Autoridad certificante local para el modo MITM del proxy.
 * La CA vive en filesDir/ca. Las hojas se generan por host y se cachean en memoria.
 */
object CaStore {
    private const val DIR = "ca"
    private const val CERT_FILE = "ca.crt"
    private const val KEY_FILE = "ca.key"
    private const val CN = "Xuper Inspector CA"
    private const val PASS = "xuper"
    private const val MAX_LEAVES = 64

    private val lock = Any()
    private val leaves = ConcurrentHashMap<String, SSLSocketFactory>()

    @Volatile private var caCert: X509Certificate? = null
    @Volatile private var caKey: PrivateKey? = null

    fun hasCa(context: Context): Boolean = File(dir(context), CERT_FILE).exists()

    fun caPem(context: Context): String = pem(requireCa(context).encoded)

    fun fingerprint(context: Context): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(requireCa(context).encoded)
        return digest.joinToString(":") { String.format("%02X", it) }
    }

    fun installIntent(context: Context): Intent =
        KeyChain.createInstallIntent().apply {
            putExtra(KeyChain.EXTRA_CERTIFICATE, requireCa(context).encoded)
            putExtra(KeyChain.EXTRA_NAME, CN)
        }

    /**
     * Android 11+ no permite entregar la CA directamente al instalador mediante
     * KeyChain.createInstallIntent(). Guarda el DER en Descargas para que el usuario
     * lo seleccione desde Ajustes > Seguridad > Instalar un certificado.
     */
    fun exportCaToDownloads(context: Context): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "Xuper Inspector CA.crt")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/x-x509-ca-cert")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Android no permitió crear el archivo del certificado en Descargas.")
        try {
            resolver.openOutputStream(uri, "w")?.use { it.write(requireCa(context).encoded) }
                ?: error("No se pudo escribir el certificado.")
            val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, ready, null, null)
            return uri
        } catch (error: Exception) {
            resolver.delete(uri, null, null)
            throw error
        }
    }

    /** Instala en el almacén de sistema usando root. Bloqueante: llamar desde IO. */
    fun installToSystem(context: Context): Boolean = try {
        val cert = requireCa(context)
        val target = "/system/etc/security/cacerts/${subjectHashOld(cert)}.0"
        val tmp = File(context.cacheDir, "xuper-ca.crt").apply {
            writeText(pem(cert.encoded))
        }
        val command = "mount -o rw,remount /system 2>/dev/null; " +
            "cp \"${tmp.absolutePath}\" \"$target\" && chmod 644 \"$target\""
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        process.waitFor() == 0
    } catch (_: Exception) {
        false
    }

    fun reset(context: Context) {
        synchronized(lock) {
            leaves.clear()
            caCert = null
            caKey = null
            dir(context).deleteRecursively()
        }
    }

    /** Fábrica de sockets de servidor con un certificado válido para [host]. */
    fun leafFactory(context: Context, host: String): SSLSocketFactory {
        leaves[host]?.let { return it }
        synchronized(lock) {
            leaves[host]?.let { return it }
            if (leaves.size >= MAX_LEAVES) leaves.clear()
            val cert = requireCa(context)
            val key = requireKey(context)
            val pair = KeyPairGenerator.getInstance("RSA")
                .apply { initialize(2048, SecureRandom()) }
                .generateKeyPair()
            val issuer = X500Name(cert.subjectX500Principal.name)
            val subject = X500Name("CN=$host")
            val now = Date()
            val builder = JcaX509v3CertificateBuilder(
                issuer,
                BigInteger(64, SecureRandom()).abs(),
                Date(now.time - 86_400_000L),
                Date(now.time + 90L * 86_400_000L),
                subject,
                pair.public
            )
            val utils = JcaX509ExtensionUtils()
            builder.addExtension(
                Extension.subjectKeyIdentifier, false,
                utils.createSubjectKeyIdentifier(SubjectPublicKeyInfo.getInstance(pair.public.encoded))
            )
            builder.addExtension(
                Extension.authorityKeyIdentifier, false,
                utils.createAuthorityKeyIdentifier(cert)
            )
            builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
            builder.addExtension(
                Extension.keyUsage, true,
                KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment)
            )
            builder.addExtension(
                Extension.extendedKeyUsage, false,
                ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth)
            )
            val names = mutableListOf(GeneralName(GeneralName.dNSName, host))
            host.count { it == '.' } >= 2 && host.substringAfter('.').count { it == '.' } >= 1
            val parent = host.substringAfter('.', "")
            if (parent.isNotBlank() && parent.count { it == '.' } >= 1) {
                names += GeneralName(GeneralName.dNSName, "*.$parent")
            }
            builder.addExtension(
                Extension.subjectAlternativeName, false, GeneralNames(names.toTypedArray())
            )
            val leaf = JcaX509CertificateConverter().getCertificate(
                builder.build(JcaContentSignerBuilder("SHA256withRSA").build(key))
            )
            val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
            store.setKeyEntry("leaf", pair.private, PASS.toCharArray(), arrayOf(leaf, cert))
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(store, PASS.toCharArray())
            val contextSsl = SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, SecureRandom())
            }
            return synchronized(lock) {
                leaves[host]?.let { return@synchronized it }
                contextSsl.socketFactory.also { leaves[host] = it }
            }
        }
    }

    private fun requireCa(context: Context): X509Certificate {
        caCert?.let { return it }
        synchronized(lock) {
            caCert?.let { return it }
            val file = File(dir(context), CERT_FILE)
            val cert = if (file.exists()) {
                CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(file.readBytes())) as X509Certificate
            } else {
                generate(context)
            }
            caCert = cert
            return cert
        }
    }

    private fun requireKey(context: Context): PrivateKey {
        caKey?.let { return it }
        synchronized(lock) {
            caKey?.let { return it }
            val file = File(dir(context), KEY_FILE)
            val key = if (file.exists()) {
                val der = Base64.decode(unpem(file.readText()), Base64.DEFAULT)
                KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
            } else {
                requireCa(context)
                caKey ?: error("CA sin clave")
            }
            caKey = key
            return key
        }
    }

    private fun generate(context: Context): X509Certificate {
        val target = dir(context).apply { mkdirs() }
        val pair = KeyPairGenerator.getInstance("RSA")
            .apply { initialize(2048, SecureRandom()) }
            .generateKeyPair()
        val name = X500Name("CN=$CN, O=Xuper Inspector, C=AR")
        val now = Date()
        val builder = JcaX509v3CertificateBuilder(
            name,
            BigInteger(64, SecureRandom()).abs(),
            Date(now.time - 86_400_000L),
            Date(now.time + 3650L * 86_400_000L),
            name,
            pair.public
        )
        val utils = JcaX509ExtensionUtils()
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        builder.addExtension(
            Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign)
        )
        builder.addExtension(
            Extension.subjectKeyIdentifier, false,
            utils.createSubjectKeyIdentifier(SubjectPublicKeyInfo.getInstance(pair.public.encoded))
        )
        val cert = JcaX509CertificateConverter().getCertificate(
            builder.build(JcaContentSignerBuilder("SHA256withRSA").build(pair.private))
        )
        File(target, CERT_FILE).writeText(pem(cert.encoded))
        File(target, KEY_FILE).writeText(pem(pair.private.encoded, "PRIVATE KEY"))
        caKey = pair.private
        return cert
    }

    private fun dir(context: Context) = File(context.filesDir, DIR)

    private fun subjectHashOld(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("MD5").digest(cert.subjectX500Principal.encoded)
        val value = (digest[0].toLong() and 0xFF) or
            ((digest[1].toLong() and 0xFF) shl 8) or
            ((digest[2].toLong() and 0xFF) shl 16) or
            ((digest[3].toLong() and 0xFF) shl 24)
        return String.format("%08x", value)
    }

    private fun pem(der: ByteArray, label: String = "CERTIFICATE"): String = buildString {
        append("-----BEGIN $label-----\n")
        Base64.encodeToString(der, Base64.NO_WRAP).chunked(64).forEach { append(it).append('\n') }
        append("-----END $label-----\n")
    }

    private fun unpem(text: String): String =
        text.lineSequence()
            .filterNot { it.startsWith("-----") }
            .joinToString("")
            .trim()
}
