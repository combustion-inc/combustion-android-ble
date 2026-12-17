package inc.combustion.framework.service

import android.content.Context
import android.content.Intent
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import kotlin.test.assertFailsWith

class CombustionServiceStartTest {

    @Test
    fun `a start Android refused can be tried again`() {
        val context = mockk<Context> {
            every { startService(any<Intent>()) } throws IllegalStateException("not allowed")
        }

        repeat(2) {
            assertFailsWith<IllegalStateException> {
                CombustionService.start(
                    context = context,
                    notification = null,
                    dfuNotificationTarget = null,
                    latestFirmware = emptyMap(),
                    onServiceStartedCallback = null,
                )
            }
        }

        verify(exactly = 2) { context.startService(any()) }
    }
}
