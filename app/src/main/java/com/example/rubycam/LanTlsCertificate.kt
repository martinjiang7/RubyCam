package com.example.rubycam

import android.content.Context
import android.util.Base64
import android.util.Log
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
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
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLServerSocketFactory

/**
 * LAN HTTPS uses a per-install **private root CA** and a hostname-scoped server leaf.
 * PCs install the root public cert once ([rootCaCertificatePem]) to avoid browser warnings.
 */
object LanTlsCertificate {
    private const val TAG = "LanTlsCert"
    private const val ROOT_KEYSTORE_FILE = "lan_root_ca.p12"
    private const val SERVER_KEYSTORE_FILE = "lan_tls.p12"
    private const val SERVER_HOSTNAME_META = "lan_tls.hostname"
    private const val ROOT_ALIAS = "rubycam-root"
    private const val SERVER_ALIAS = "rubycam"
    private const val KEYSTORE_PASSWORD = "rubycam-lan"
    private const val ROOT_VALIDITY_YEARS = 20
    private const val SERVER_VALIDITY_YEARS = 10
    private const val ROOT_DN = "CN=RubyCam LAN Root CA, O=RubyCam"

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
        val keyStore = loadOrCreateServerKeyStore(context, hostname)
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

    /** PEM-encoded root CA certificate for browser/OS trust store installation. */
    fun rootCaCertificatePem(context: Context): ByteArray {
        val rootCert = loadOrCreateRootCa(context).second
        return certificateToPem(rootCert)
    }

    private fun certificateToPem(cert: X509Certificate): ByteArray {
        val b64 = Base64.encodeToString(cert.encoded, Base64.NO_WRAP)
        val body = b64.chunked(64).joinToString("\n")
        return "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n"
            .toByteArray(Charsets.US_ASCII)
    }

    private fun loadOrCreateServerKeyStore(context: Context, hostname: String): KeyStore {
        val file = File(context.filesDir, SERVER_KEYSTORE_FILE)
        val metaFile = File(context.filesDir, SERVER_HOSTNAME_META)
        val rootFile = File(context.filesDir, ROOT_KEYSTORE_FILE)
        if (file.isFile && metaFile.isFile && metaFile.readText().trim() == hostname && rootFile.isFile) {
            try {
                val ks =
                    KeyStore.getInstance("PKCS12").apply {
                        FileInputStream(file).use { load(it, KEYSTORE_PASSWORD.toCharArray()) }
                    }
                val chain = ks.getCertificateChain(SERVER_ALIAS)
                if (chain != null && chain.size >= 2) {
                    return ks
                }
                Log.i(TAG, "server keystore missing private-CA chain, regenerating")
            } catch (e: Exception) {
                Log.w(TAG, "server keystore load failed, regenerating", e)
            }
        }
        val (rootKey, rootCert) = loadOrCreateRootCa(context)
        val keyStore = generateServerKeyStore(hostname, rootKey, rootCert)
        FileOutputStream(file).use { keyStore.store(it, KEYSTORE_PASSWORD.toCharArray()) }
        metaFile.writeText(hostname)
        Log.i(TAG, "generated LAN TLS server leaf for $hostname (signed by private CA)")
        return keyStore
    }

    private fun loadOrCreateRootCa(context: Context): Pair<PrivateKey, X509Certificate> {
        val file = File(context.filesDir, ROOT_KEYSTORE_FILE)
        if (file.isFile) {
            try {
                val ks = KeyStore.getInstance("PKCS12").apply {
                    FileInputStream(file).use { load(it, KEYSTORE_PASSWORD.toCharArray()) }
                }
                val key = ks.getKey(ROOT_ALIAS, KEYSTORE_PASSWORD.toCharArray()) as PrivateKey
                val cert = ks.getCertificate(ROOT_ALIAS) as X509Certificate
                return key to cert
            } catch (e: Exception) {
                Log.w(TAG, "root CA keystore load failed, regenerating", e)
            }
        }
        val keyPair =
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }.genKeyPair()
        val rootCert = generateRootCaCert(keyPair)
        val ks =
            KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry(
                    ROOT_ALIAS,
                    keyPair.private,
                    KEYSTORE_PASSWORD.toCharArray(),
                    arrayOf(rootCert),
                )
            }
        FileOutputStream(file).use { ks.store(it, KEYSTORE_PASSWORD.toCharArray()) }
        Log.i(TAG, "generated private LAN root CA")
        return keyPair.private to rootCert
    }

    private fun generateServerKeyStore(
        hostname: String,
        rootPrivateKey: PrivateKey,
        rootCert: X509Certificate,
    ): KeyStore {
        val serverKeyPair =
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }.genKeyPair()
        val leafCert = signServerLeaf(hostname, serverKeyPair, rootCert, rootPrivateKey)
        return KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry(
                SERVER_ALIAS,
                serverKeyPair.private,
                KEYSTORE_PASSWORD.toCharArray(),
                arrayOf(leafCert, rootCert),
            )
        }
    }

    private fun generateRootCaCert(keyPair: KeyPair): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now)
        val notAfter = Date(now + ROOT_VALIDITY_YEARS * 365L * 24 * 60 * 60 * 1000)
        val subject = X500Name(ROOT_DN)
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
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        builder.addExtension(
            Extension.keyUsage,
            true,
            KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign),
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        return JcaX509CertificateConverter().getCertificate(builder.build(signer))
    }

    private fun signServerLeaf(
        hostname: String,
        serverKeyPair: KeyPair,
        rootCert: X509Certificate,
        rootPrivateKey: PrivateKey,
    ): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now)
        val notAfter = Date(now + SERVER_VALIDITY_YEARS * 365L * 24 * 60 * 60 * 1000)
        val issuer = X500Name(ROOT_DN)
        val subject = X500Name("CN=$hostname")
        val serial = BigInteger.valueOf(now + 1)
        val builder =
            JcaX509v3CertificateBuilder(
                issuer,
                serial,
                notBefore,
                notAfter,
                subject,
                serverKeyPair.public,
            )
        val san =
            GeneralNames(
                arrayOf(
                    GeneralName(GeneralName.dNSName, hostname),
                    GeneralName(GeneralName.dNSName, "localhost"),
                ),
            )
        builder.addExtension(Extension.subjectAlternativeName, false, san)
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
        builder.addExtension(
            Extension.keyUsage,
            true,
            KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment),
        )
        builder.addExtension(
            Extension.extendedKeyUsage,
            false,
            ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth),
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(rootPrivateKey)
        return JcaX509CertificateConverter().getCertificate(builder.build(signer))
    }

    /** Bind address for mDNS — prefer wlan IPv4. */
    fun bindAddress(context: Context, ipv4: String): InetAddress =
        InetAddress.getByName(ipv4)
}
