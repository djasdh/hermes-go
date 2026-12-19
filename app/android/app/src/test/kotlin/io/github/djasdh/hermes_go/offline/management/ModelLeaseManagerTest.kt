package io.github.djasdh.hermes_go.offline.management

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelLeaseManagerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun installedModel(name: String = "embed"): InstalledFixture {
        val base = File(temp.root, "repo-$name")
        val repository = RepositoryFixture(File(base, "models"), File(base, "cache"))
        val bytes = "model-bytes-for-$name".toByteArray()
        val descriptor = DescriptorFixture("org.example/$name", "1.0", "model.litertlm", bytes)
        val source = File(temp.root, "$name-source.bin").apply { writeBytes(bytes) }
        return repository.importVerified(descriptor, source)
    }

    @Test
    fun leasesReuseLoadedHandleAndUnloadOnlyAfterLastLeaseCloses() {
        val model = installedModel()
        val loader = LoaderProbe()
        val manager = LeaseManagerFixture(loader)

        val first = manager.acquire(model)
        val second = manager.acquire(model)
        assertEquals("同一模型的多个租约只能加载一次", 1, loader.loadCalls.get())
        assertEquals(1, manager.loadedCount())
        assertSame("同一模型的所有租约应共享同一个已加载句柄", first.handle, second.handle)
        assertEquals(model.id, first.model.id)
        assertEquals(model.version, first.model.version)
        assertEquals(model.file, first.model.file)

        first.close()
        assertEquals("仍有第二个租约时不得卸载", 0, (first.handle as FakeLoadedHandle).closeCalls.get())
        assertEquals(1, manager.loadedCount())

        first.close()
        assertEquals("lease.close 必须幂等且不能误释放其他租约", 0, (first.handle as FakeLoadedHandle).closeCalls.get())
        assertEquals(1, manager.loadedCount())

        second.close()
        assertEquals("最后一个租约关闭时应卸载一次", 1, (second.handle as FakeLoadedHandle).closeCalls.get())
        assertEquals(0, manager.loadedCount())

        second.close()
        assertEquals("重复关闭已结束的租约不得再次卸载", 1, (second.handle as FakeLoadedHandle).closeCalls.get())
        assertEquals(0, manager.loadedCount())

        val reloaded = manager.acquire(model)
        assertEquals("全部释放后再次获取应重新加载模型", 2, loader.loadCalls.get())
        assertEquals(1, manager.loadedCount())
        assertNotSame("重新加载应得到新的模型句柄", first.handle, reloaded.handle)
        assertEquals(0, (reloaded.handle as FakeLoadedHandle).closeCalls.get())
        reloaded.close()
        assertEquals(1, (reloaded.handle as FakeLoadedHandle).closeCalls.get())
        assertEquals(0, manager.loadedCount())
    }

    @Test
    fun failedLoadDoesNotPoisonPoolAndCanBeRetried() {
        val model = installedModel("retry")
        val loader = LoaderProbe().apply {
            failure = IllegalStateException("load failed")
            failOnce = true
        }
        val manager = LeaseManagerFixture(loader)

        var failed = false
        try {
            manager.acquire(model)
        } catch (_: Throwable) {
            failed = true
        }
        assertTrue("模型加载失败时 acquire 必须抛出错误", failed)
        assertEquals(0, manager.loadedCount())

        val lease = manager.acquire(model)
        assertEquals("失败后再次 acquire 应重新调用 loader", 2, loader.loadCalls.get())
        assertEquals(1, manager.loadedCount())
        assertEquals(1, loader.handles.size)
        lease.close()
        assertEquals(1, (lease.handle as FakeLoadedHandle).closeCalls.get())
        assertEquals(0, manager.loadedCount())
    }

    @Test
    fun concurrentAcquiresLoadOnceAndReleaseOnlyWhenAllLeasesClosed() {
        val model = installedModel("concurrent")
        val loader = LoaderProbe()
        val manager = LeaseManagerFixture(loader)
        val threads = 8
        val barrier = CyclicBarrier(threads)
        val acquired = arrayOfNulls<LeaseFixture>(threads)
        val errors = CopyOnWriteArrayList<Throwable>()
        val workers = (0 until threads).map { index ->
            Thread {
                try {
                    barrier.await(5, TimeUnit.SECONDS)
                    acquired[index] = manager.acquire(model)
                } catch (error: Throwable) {
                    errors += error
                }
            }
        }
        workers.forEach { it.start() }
        workers.forEach { it.join(10_000) }

        assertTrue("并发 acquire 不应失败：$errors", errors.isEmpty())
        assertEquals("并发获取同一模型只应加载一次", 1, loader.loadCalls.get())
        assertEquals(1, manager.loadedCount())
        val leases = acquired.map { it ?: throw AssertionError("存在未完成 acquire 的线程") }
        val handle = leases.first().handle
        assertTrue("所有并发租约应共享同一句柄", leases.all { it.handle === handle })

        val closeBarrier = CyclicBarrier(threads - 1)
        val closeErrors = CopyOnWriteArrayList<Throwable>()
        val closers = leases.dropLast(1).map { lease ->
            Thread {
                try {
                    closeBarrier.await(5, TimeUnit.SECONDS)
                    lease.close()
                } catch (error: Throwable) {
                    closeErrors += error
                }
            }
        }
        closers.forEach { it.start() }
        closers.forEach { it.join(10_000) }

        assertTrue("并发释放租约不应失败：$closeErrors", closeErrors.isEmpty())
        assertEquals("还有最后一个租约时不得卸载", 0, (handle as FakeLoadedHandle).closeCalls.get())
        assertEquals(1, manager.loadedCount())

        leases.last().close()
        assertEquals("最后一个租约关闭后应卸载一次", 1, (handle as FakeLoadedHandle).closeCalls.get())
        assertEquals(0, manager.loadedCount())
    }
}
