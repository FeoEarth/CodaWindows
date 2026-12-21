// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import java.awt.EventQueue
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

class FilePickerTest {
    @Test fun derivesSaveFilterWithoutChangingUnicodeFilename() {
        assertEquals(listOf("png","jpg"), pickerExtensions("我的 报告.PNG",listOf(".png","JPG","*.*","png;*.exe")))
        assertEquals(emptyList(),pickerExtensions(null,emptyList()))
    }

    @Test(timeout = 5000) fun completionBeforeEnterAndFailuresResumeEdt() {
        EventQueue.invokeAndWait {
            val cancelled = AtomicBoolean()
            assertEquals("音乐 文件",pickerLoop(cancelled) { "音乐 文件" })
            assertFailsWith<IOException> { pickerLoop(cancelled) { error("initialization failed") } }
        }
    }

    @Test(timeout = 8000) fun ownerlessCancellationSurvivesAwtIdleShutdown() {
        EventQueue.invokeAndWait {
            val cancelled = AtomicBoolean()
            val closed = CountDownLatch(1)
            val value = pickerLoop(cancelled) {
                // No displayable peers. Let the EDT sit idle beyond AWT's
                // one-second auto-shutdown interval before posting cancellation.
                Thread.sleep(1600)
                EventQueue.invokeLater { cancelled.set(true); closed.countDown() }
                check(closed.await(3,TimeUnit.SECONDS))
                cancelled.get()
            }
            assertTrue(value)
        }
    }

    @Test(timeout = 5000) fun cancellationCanBeDeliveredWhileStaWaits() {
        EventQueue.invokeAndWait {
            val cancelled = AtomicBoolean()
            val signal = CountDownLatch(1)
            val result = pickerLoop(cancelled) {
                check(!EventQueue.isDispatchThread())
                EventQueue.invokeLater { cancelled.set(true); signal.countDown() }
                signal.await(2,TimeUnit.SECONDS) && cancelled.get()
            }
            assertTrue(result)
        }
    }
}
