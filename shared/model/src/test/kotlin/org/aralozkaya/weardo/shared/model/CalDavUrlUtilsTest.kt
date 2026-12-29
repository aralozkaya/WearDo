package org.aralozkaya.weardo.shared.model

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CalDavUrlUtilsTest {

    @Test
    fun isSameOrigin_canonicalizesUnicodeAndPunycodeHosts() {
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://bücher.example/dav/", "https://xn--bcher-kva.example/tasks/"),
        ).isTrue()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://BÜCHER.EXAMPLE/dav/", "https://xn--bcher-kva.example/tasks/"),
        ).isTrue()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://b%C3%BCcher.example/dav/", "https://xn--bcher-kva.example/tasks/"),
        ).isTrue()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://bücher.example:443/dav/", "https://xn--bcher-kva.example/tasks/"),
        ).isTrue()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://bücher.example:/dav/", "https://xn--bcher-kva.example/tasks/"),
        ).isTrue()
    }

    @Test
    fun isSameOrigin_canonicalizesEquivalentIpv6AndIpv4MappedLiterals() {
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://[2001:db8:0::1]/dav/", "https://[2001:db8::1]/tasks/"),
        ).isTrue()
        assertThat(
            CalDavUrlUtils.isSameOrigin(
                "https://[2001:0DB8:0000:0000:0000:0000:0000:0001]:443/a/",
                "https://[2001:db8::1]/b/",
            ),
        ).isTrue()
        assertThat(
            CalDavUrlUtils.isSameOrigin("http://[::1]/", "http://[0:0:0:0:0:0:0:1]:80/"),
        ).isTrue()
        assertThat(
            CalDavUrlUtils.isSameOrigin("http://[::ffff:127.0.0.1]/", "http://127.0.0.1/"),
        ).isTrue()
        assertThat(
            CalDavUrlUtils.isSameOrigin("http://[::ffff:c000:0280]/", "http://192.0.2.128/"),
        ).isTrue()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://[1:2:3:4:5:6:7::]/", "https://[1:2:3:4:5:6:7:0]/"),
        ).isTrue()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://[1:2:3:4:5:6:192.0.2.1]/", "https://[1:2:3:4:5:6:c000:0201]/"),
        ).isTrue()
    }

    @Test
    fun isSameOrigin_rejectsDifferingPortsSchemesUserinfoMismatchAndInvalidInputs() {
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://bücher.example/", "https://bücher.example:8443/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://[2001:db8::1]/", "https://[2001:db8::1]:8443/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("http://bücher.example/", "https://bücher.example/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://user:pass@bücher.example/dav/", "https://xn--bcher-kva.example/tasks/"),
        ).isTrue()

        // Invalid or unsupported inputs fail closed without throwing.
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://[1:2:3:4:5:6:7::8]/", "https://[1:2:3:4:5:6:7::8]/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://[1:2:3:4:5:6:7:8::]/", "https://[1:2:3:4:5:6:7:8::]/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://[::1:2:3:4:5:6:7:8]/", "https://[::1:2:3:4:5:6:7:8]/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://[1:2:3:4:5:6::192.0.2.1]/", "https://[1:2:3:4:5:6::192.0.2.1]/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://[1:2:3:4:5:6:7:192.0.2.1]/", "https://[1:2:3:4:5:6:7:192.0.2.1]/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://[::1.2.3.4.5]/", "https://[::1.2.3.4.5]/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://[fe80::1%25eth0]/", "https://[fe80::1%25eth0]/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://2001:db8::1/", "https://[2001:db8::1]/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://example.com:0/", "https://example.com:0/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://example.com:65536/", "https://example.com:65536/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("https://example.com:abc/", "https://example.com:abc/"),
        ).isFalse()
        assertThat(
            CalDavUrlUtils.isSameOrigin("ftp://example.com/", "ftp://example.com/"),
        ).isFalse()
    }

    @Test
    fun compareCodePoints_matchesUtf8OrderForFullwidthAndEmoji() {
        assertThat(CalDavUrlUtils.compareCodePoints("Ａ Tasks", "😀 Tasks")).isLessThan(0)
        assertThat(CalDavUrlUtils.compareCodePoints("😀 Tasks", "Ａ Tasks")).isGreaterThan(0)
        assertThat(CalDavUrlUtils.compareCodePoints("Tasks", "Tasks")).isEqualTo(0)
    }
}
