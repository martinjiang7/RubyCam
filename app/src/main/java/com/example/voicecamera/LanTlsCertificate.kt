package com.example.voicecamera

import android.content.Context
import android.util.Log
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Security
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLServerSocketFactory

/**
 * Long-lived self-signed TLS cert for LAN HTTPS. SAN matches [hostname] only (no IP SAN).
 */
object LanTlsCertificate {
    private const val TAG = "LanTlsCert"
    private const val KEYSTORE_FILE = "lan_tls.p12"
    private const val KEY_ALIAS = "voicecamera"
    private const val KEYSTORE_PASSWORD = "voicecamera-lan"
    private const val VALIDITY_YEARS = 10

    init {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(BouncyCastleProvider())
        }
    }

    fun openServerSocket(
        context: Context,
        hostname: String,
        port: Int,
        bindAddress: InetAddress,
    ): SSLServerSocket {
        val keyStore = loadOrCreateKeyStore(context, hostname)
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, KEYSTORE_PASSWORD.toCharArray())
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, null, SecureRandom())
        val factory = sslContext.serverSocketFactory as SSLServerSocketFactory
        val socket = factory.createServerSocket() as SSLServerSocket
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(bindAddress, port))
        socket.enabledProtocols = socket.supportedProtocols.filter { !it.contains("SSL") }.toTypedArray()
        return socket
    }

    private fun loadOrCreateKeyStore(context: Context, hostname: String): KeyStore {
        val file = File(context.filesDir, KEYSTORE_FILE)
        val metaFile = File(context.filesDir, "$KEYSTORE_FILE.hostname")
        if (file.isFile && metaFile.isFile && metaFile.readText().trim() == hostname) {
            try {
                return KeyStore.getInstance("PKCS12").apply {
                    FileInputStream(file).use { load(it, KEYSTORE_PASSWORD.toCharArray()) }
                }
            } catch (e: Exception) {
                Log.w(TAG, "keystore load failed, regenerating", e)
            }
        }
        val keyStore = generateKeyStore(hostname)
        FileOutputStream(file).use { keyStore.store(it, KEYSTORE_PASSWORD.toCharArray()) }
        metaFile.writeText(hostname)
        Log.i(TAG, "generated LAN TLS cert for $hostname")
        return keyStore
    }

    private fun generateKeyStore(hostname: String): KeyStore {
        val keyPair =
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }.genKeyPair()
        val cert = selfSignedCert(hostname, keyPair)
        return KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry(
                KEY_ALIAS,
                keyPair.private,
                KEYSTORE_PASSWORD.toCharArray(),
                arrayOf(cert),
            )
        }
    }

    private fun selfSignedCert(hostname: String, keyPair: KeyPair): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now)
        val notAfter = Date(now + VALIDITY_YEARS * 365L * 24 * 60 * 60 * 1000)
        val subject = X500Name("CN=$hostname")
        val serial = BigInteger.valueOf(now)
        val builder =
            JcaX509v3CertificateBuilder(
                subject,
                serial,
                notBefore,
                notAfter,
                subject,
                keyPair.public,
            )
        val san =
            GeneralNames(
                arrayOf(
                    GeneralName(GeneralName.dNSName, hostname),
                    GeneralName(GeneralName.dNSName, "localhost"),
                ),
            )
        builder.addExtension(Extension.subjectAlternativeName, false, san)
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        builder.addExtension(
            Extension.keyUsage,
            true,
            KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment),
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        return JcaX509CertificateConverter().getCertificate(builder.build(signer))
    }

    /** Bind address for mDNS — prefer wlan IPv4. */
    fun bindAddress(context: Context, ipv4: String): InetAddress =
        InetAddress.getByName(ipv4)
}
