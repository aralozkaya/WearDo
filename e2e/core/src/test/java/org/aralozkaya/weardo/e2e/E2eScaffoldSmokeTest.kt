package org.aralozkaya.weardo.e2e

import com.google.common.truth.Truth.assertThat
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import org.junit.Test

class E2eScaffoldSmokeTest {
    @Test
    fun syncContractConstants_areConfigured() {
        assertThat(WearDataLayerContract.CAPABILITY_WATCH_INSTALLED)
            .isEqualTo("wear_do_watch_installed")
    }
}
