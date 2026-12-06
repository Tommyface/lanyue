package io.lanread.app.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * L2-7 接线：`SyncWorker` 从「凡是异常就 retry」改成按 [SyncRetryPolicy] 分类。
 *
 * 这些断言锁的是用户实际感受：密码填错不该无限重试（否则电池和日志都受罪），
 * 网络抖动不该让用户等到下一个定时周期才发现没同步。
 */
class SyncRetryPolicyTest {

    @Test
    fun `鉴权失败不重试`() {
        assertFalse(
            SyncRetryPolicy.shouldRetry(
                WebDavException("网盘鉴权失败（HTTP 401），请检查账号或应用密码")
            )
        )
        assertFalse(SyncRetryPolicy.shouldRetry(WebDavException("鉴权失败，请检查 WebDAV 用户名和密码")))
    }

    @Test
    fun `未配置地址不重试`() {
        assertFalse(SyncRetryPolicy.shouldRetry(WebDavException("未配置 WebDAV 地址")))
    }

    @Test
    fun `网络抖动要重试`() {
        assertTrue(SyncRetryPolicy.shouldRetry(WebDavException("网络错误：timeout")))
        assertTrue(SyncRetryPolicy.shouldRetry(SocketTimeoutException("timeout")))
        assertTrue(SyncRetryPolicy.shouldRetry(IOException("connection reset")))
    }

    @Test
    fun `格式与版本错误不重试`() {
        assertFalse(SyncRetryPolicy.shouldRetry(SyncFormatException("云端清单不可解析")))
        assertFalse(SyncRetryPolicy.shouldRetry(UnsupportedSchemaException(remoteSchema = 3, supported = 2)))
    }

    @Test
    fun `其它本地异常不重试`() {
        assertFalse(SyncRetryPolicy.shouldRetry(IllegalStateException("数据库关闭")))
        assertFalse(SyncRetryPolicy.shouldRetry(RuntimeException("未知")))
    }
}
