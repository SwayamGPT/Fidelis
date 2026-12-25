package com.fidelis.player

import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fidelis.player.acquire.Fallocate
import com.fidelis.stream.RealFileOps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** C4 / C15 on Android: stream-cache space is physically reserved (not sparse) and reads back as zeros. */
@RunWith(AndroidJUnit4::class)
class FallocateTest {
    @Test fun reserve_allocates_real_blocks_on_the_app_file_system() {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "alloc-test").apply { deleteRecursively(); mkdirs() }
        try {
            val f = File(dir, "data"); val size = 48L shl 20
            RealFileOps(Fallocate).open(f.path).use { h ->
                assertTrue("posix_fallocate reserved the space", h.reserve(size))
                assertEquals(size, h.size())
                val st = Os.stat(f.path)
                val allocated = st.st_blocks * 512
                val fs = File("/proc/mounts").readLines().firstOrNull { it.split(" ").getOrNull(1) == "/data" }?.split(" ")?.getOrNull(2)
                println("fallocate test: /data is $fs; $allocated bytes allocated for a $size-byte file")
                assertTrue("allocated $allocated bytes, at least $size (not sparse)", allocated >= size)
                val buf = ByteArray(1 shl 20)
                for (pos in listOf(0L, size / 2, size - buf.size)) {
                    assertEquals(buf.size, h.read(pos, buf, 0, buf.size))
                    assertTrue("reserved space reads as zeros at $pos", buf.all { it == 0.toByte() })
                }
            }
        } finally { dir.deleteRecursively() }
    }
}
