package io.openwaters.slackwater.android.data

import android.net.http.X509TrustManagerExtensions
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.iwls.IwlsFetch
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * IWLS serves a chain that ends at Sectigo's R46 root, which Android's own trust store first ships in Android 15.
 * The app carries the root for earlier versions, and trusts it for the IWLS host alone.
 */
class IwlsTrustTest {
    private val roots = InstrumentationRegistry.getInstrumentation().targetContext.resources
        .openRawResource(R.raw.sectigo_root_r46)
        .use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
        .map { it as X509Certificate }

    private val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).let { factory ->
        factory.init(null as KeyStore?)
        X509TrustManagerExtensions(factory.trustManagers.filterIsInstance<X509TrustManager>().first())
    }

    // Android trusts every certificate in the file, so one more than the root would be one more anchor.
    @Test fun bundledFileHoldsOnlySectigoR46() {
        val fingerprints = roots.map { root ->
            MessageDigest.getInstance("SHA-256").digest(root.encoded).joinToString("") { "%02x".format(it) }
        }
        assertEquals(listOf("7bb647a62aeeac88bf257aa522d01ffea395e0ab45c73f93f65654ec38f25a06"), fingerprints)
    }

    // Not from Android 15: with system anchors alone the platform asks for Certificate Transparency proofs, which a
    // bare root cannot carry.
    @Test fun iwlsHostTrustsTheRoot() {
        assumeTrue("Android 15 and later use the system store alone", Build.VERSION.SDK_INT < 35)
        trust.checkServerTrusted(roots.toTypedArray(), "RSA", URL(IwlsFetch.BASE).host)
    }

    @Test fun systemStoreHoldsTheRootWhereTheAppCarriesNone() {
        assumeTrue("Earlier versions use the app's copy", Build.VERSION.SDK_INT >= 35)
        val system = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        val held = system.aliases().asSequence()
            .filter { it.startsWith("system:") }
            .map { system.getCertificate(it) }
        assertTrue(held.any { it == roots.single() })
    }

    // Android 14's store can gain the root in a system update, so only earlier versions are known to lack it.
    @Test fun otherHostsDoNotTrustTheRoot() {
        assumeTrue("The system store may hold the root from Android 14", Build.VERSION.SDK_INT < 34)
        assertThrows(CertificateException::class.java) {
            trust.checkServerTrusted(roots.toTypedArray(), "RSA", "tiles.openfreemap.org")
        }
    }
}
