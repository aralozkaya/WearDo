import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WearDoVersioningTest {

    @Test
    fun normalizesStandardTags() {
        assertEquals("1.2.3", WearDoVersioning.normalize("v1.2.3", isLocalDev = false).versionName)
        assertEquals("1.2.3", WearDoVersioning.normalize("V1.2.3", isLocalDev = false).versionName)
        assertEquals("1.2.3", WearDoVersioning.normalize("1.2.3", isLocalDev = false).versionName)
        assertEquals("1.2.0", WearDoVersioning.normalize("v1.2", isLocalDev = false).versionName)
        assertEquals("1.0.0", WearDoVersioning.normalize("v1", isLocalDev = false).versionName)
        assertEquals("2.0.0", WearDoVersioning.normalize("release/v2.0.0", isLocalDev = false).versionName)
        assertEquals("1.2.3", WearDoVersioning.normalize("refs/tags/v1.2.3", isLocalDev = false).versionName)
        assertEquals("1.2.3", WearDoVersioning.normalize("v1.2.3+45", isLocalDev = false).versionName)
    }

    @Test
    fun normalizesPrefixPrereleaseTags() {
        assertEquals("1.2.3-alpha", WearDoVersioning.normalize("alpha-1.2.3", isLocalDev = false).versionName)
        assertEquals("1.2.3-alpha", WearDoVersioning.normalize("alpha-v1.2.3", isLocalDev = false).versionName)
        assertEquals("1.2.3-alpha", WearDoVersioning.normalize("alpha/v1.2.3", isLocalDev = false).versionName)
        assertEquals("1.2.3-alpha", WearDoVersioning.normalize("alpha1.2.3", isLocalDev = false).versionName)
        assertEquals("1.2.3-alpha.2", WearDoVersioning.normalize("alpha2-v1.2.3", isLocalDev = false).versionName)
        assertEquals("1.2.3-beta.3", WearDoVersioning.normalize("beta.3-1.2.3", isLocalDev = false).versionName)
        assertEquals("2.0.0-rc.1", WearDoVersioning.normalize("rc1-v2.0.0", isLocalDev = false).versionName)
        assertEquals("1.2.0-preview", WearDoVersioning.normalize("preview_1.2", isLocalDev = false).versionName)
        assertEquals("1.0.0-nightly", WearDoVersioning.normalize("nightly-1.0.0", isLocalDev = false).versionName)
    }

    @Test
    fun normalizesSuffixPrereleaseTags() {
        assertEquals("1.2.3-alpha", WearDoVersioning.normalize("v1.2.3-alpha", isLocalDev = false).versionName)
        assertEquals("1.2.3-alpha.1", WearDoVersioning.normalize("v1.2.3-alpha.1", isLocalDev = false).versionName)
        assertEquals("1.2.3-alpha.2", WearDoVersioning.normalize("v1.2.3-alpha2", isLocalDev = false).versionName)
        assertEquals("1.2.3-alpha.1", WearDoVersioning.normalize("v1.2.3a1", isLocalDev = false).versionName)
        assertEquals("1.2.3-beta.2", WearDoVersioning.normalize("v1.2.3-beta.2", isLocalDev = false).versionName)
        assertEquals("1.2.3-beta.2", WearDoVersioning.normalize("v1.2.3b2", isLocalDev = false).versionName)
        assertEquals("1.2.3-rc.1", WearDoVersioning.normalize("v1.2.3-rc1", isLocalDev = false).versionName)
        assertEquals("1.2.3-beta.3", WearDoVersioning.normalize("v1.2.3_beta_3", isLocalDev = false).versionName)
    }

    @Test
    fun handlesLocalDevAndReleaseModes() {
        val noTagLocal = WearDoVersioning.normalize(null, isLocalDev = true)
        assertEquals("0.0.0-dev", noTagLocal.versionName)
        assertEquals(1, noTagLocal.versionCode)
        assertTrue(noTagLocal.isLocalDev)

        val stableLocal = WearDoVersioning.normalize("v1.2.3", isLocalDev = true)
        assertEquals("1.2.3-dev", stableLocal.versionName)

        val betaLocal = WearDoVersioning.normalize("beta-1.2.3", isLocalDev = true)
        assertEquals("1.2.3-beta-dev", betaLocal.versionName)

        val devLocal = WearDoVersioning.normalize("dev-1.2.3", isLocalDev = true)
        assertEquals("1.2.3-dev", devLocal.versionName)

        val releaseStable = WearDoVersioning.normalize("v1.2.3", isLocalDev = false)
        assertEquals("1.2.3", releaseStable.versionName)
        assertFalse(releaseStable.versionName.contains("-dev"))
        assertFalse(releaseStable.isLocalDev)
    }

    @Test
    fun versionCodesAreStrictlyMonotonic() {
        val ordered = listOf(
            WearDoVersioning.normalize(null, isLocalDev = true),
            WearDoVersioning.normalize("v0.0.0-alpha.1", isLocalDev = false),
            WearDoVersioning.normalize("v0.0.0-beta.1", isLocalDev = false),
            WearDoVersioning.normalize("v0.0.0-rc.1", isLocalDev = false),
            WearDoVersioning.normalize("v0.0.0", isLocalDev = false),
            WearDoVersioning.normalize("v0.1.0-alpha", isLocalDev = false),
            WearDoVersioning.normalize("v0.1.0-alpha.1", isLocalDev = false),
            WearDoVersioning.normalize("v0.1.0-alpha.2", isLocalDev = false),
            WearDoVersioning.normalize("v0.1.0-beta.1", isLocalDev = false),
            WearDoVersioning.normalize("v0.1.0-rc.1", isLocalDev = false),
            WearDoVersioning.normalize("v0.1.0", isLocalDev = false),
            WearDoVersioning.normalize("v1.0.0-alpha.1", isLocalDev = false),
            WearDoVersioning.normalize("v1.0.0-beta.1", isLocalDev = false),
            WearDoVersioning.normalize("v1.0.0-rc.1", isLocalDev = false),
            WearDoVersioning.normalize("v1.0.0", isLocalDev = false),
            WearDoVersioning.normalize("v1.0.1", isLocalDev = false),
            WearDoVersioning.normalize("v2.0.0", isLocalDev = false),
        )
        for (i in 0 until ordered.lastIndex) {
            assertTrue(
                "Expected ${ordered[i].versionName} (${ordered[i].versionCode}) < ${ordered[i + 1].versionName} (${ordered[i + 1].versionCode})",
                ordered[i].versionCode < ordered[i + 1].versionCode,
            )
        }
        assertEquals(900, WearDoVersioning.normalize("v0.0.0", isLocalDev = false).versionCode)
        assertEquals(1, WearDoVersioning.normalize("not-a-version", isLocalDev = false).versionCode)
    }

    @Test
    fun rejectsOutOfRangeVersionComponentsInsteadOfColliding() {
        val invalidTags = listOf("v201.0.0", "v1.100.0", "v1.2.100", "v1.0.0-rc.200", "v1.0.0-preview.100")
        for (tag in invalidTags) {
            var threw = false
            try {
                WearDoVersioning.normalize(tag, isLocalDev = false)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected IllegalArgumentException for tag '$tag'", threw)
        }
    }
}
