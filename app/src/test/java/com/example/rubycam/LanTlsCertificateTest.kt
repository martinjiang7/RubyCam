package com.example.rubycam

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory

@RunWith(RobolectricTestRunner::class)
class LanTlsCertificateTest {

    @Test
    fun rootCaPem_parsesAsX509Certificate() {
        val context = RuntimeEnvironment.getApplication()
        val pem = LanTlsCertificate.rootCaCertificatePem(context)
        val cert =
            CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(pem))
        assertTrue(cert.type.equals("X.509", ignoreCase = true))
        assertTrue(cert.encoded.isNotEmpty())
    }
}
