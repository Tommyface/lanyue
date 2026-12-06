package io.lanread.app.sync

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * WebDAV 客户端测试：ETag 读取、条件写、限流退避、错误语义。
 *
 * 仓库需要新增测试依赖：
 * ```
 * testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
 * ```
 */
class WebDavClientTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client(sleeper: (Long) -> Unit = {}): WebDavClient = WebDavClient(
        server = server.url("/dav").toString(),
        user = "reader",
        pass = "secret",
        throttleMillis = 0L,
        sleeper = sleeper,
    )

    // ---------- fetch ----------

    @Test
    fun `云端没有备份时返回 exists=false`() {
        server.enqueue(MockResponse().setResponseCode(404))

        val remote = client().fetch()

        assertFalse(remote.exists)
        assertNull(remote.bytes)
    }

    @Test
    fun `拉取备份时带回 ETag 并去掉引号前缀`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("ETag", "W/\"abc123\"")
                .setBody("{\"app\":\"LanRead\"}")
        )

        val remote = client().fetch()

        assertTrue(remote.exists)
        assertEquals("abc123", remote.etag)
        assertEquals("{\"app\":\"LanRead\"}", String(remote.bytes!!, Charsets.UTF_8))
    }

    @Test
    fun `鉴权失败抛 WebDavException 而不是返回空数据`() {
        server.enqueue(MockResponse().setResponseCode(401))

        try {
            client().fetch()
            fail("401 应当抛异常，否则引擎会把空内容当成远端真实状态")
        } catch (expected: WebDavException) {
            assertTrue(expected.message!!.contains("鉴权失败"))
        }
    }

    @Test
    fun `空响应体视为异常避免误判为空库`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(""))

        try {
            client().fetch()
            fail("空备份必须当作错误处理")
        } catch (expected: WebDavException) {
            assertTrue(expected.message!!.contains("为空"))
        }
    }

    // ---------- upload ----------

    @Test
    fun `上传时带上 If-Match 与 ETag`() {
        server.enqueue(MockResponse().setResponseCode(201)) // MKCOL
        server.enqueue(MockResponse().setResponseCode(200).addHeader("ETag", "\"newtag\""))

        val result = client().upload("{}".toByteArray(), ifMatch = "oldtag")

        assertTrue(result is PutResult.Ok)
        assertEquals("newtag", (result as PutResult.Ok).etag)

        server.takeRequest() // MKCOL
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("oldtag", put.getHeader("If-Match"))
        assertTrue(put.path!!.endsWith("/lanread-backup.json"))
    }

    @Test
    fun `首次上传使用 If-None-Match 防止互相覆盖`() {
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(201))

        client().upload("{}".toByteArray(), createOnly = true)

        server.takeRequest()
        val put = server.takeRequest()
        assertEquals("*", put.getHeader("If-None-Match"))
        assertNull(put.getHeader("If-Match"))
    }

    @Test
    fun `412 返回 PreconditionFailed 供引擎重新合并`() {
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(412))

        val result = client().upload("{}".toByteArray(), ifMatch = "stale")

        assertTrue(result is PutResult.PreconditionFailed)
    }

    @Test
    fun `429 时按 Retry-After 退避后重试成功`() {
        server.enqueue(MockResponse().setResponseCode(201)) // MKCOL
        server.enqueue(
            MockResponse().setResponseCode(429).addHeader("Retry-After", "0")
        )
        server.enqueue(MockResponse().setResponseCode(200).addHeader("ETag", "\"ok\""))

        val waits = ArrayList<Long>()
        val result = client(sleeper = { waits.add(it) }).upload("{}".toByteArray())

        assertTrue(result is PutResult.Ok)
        assertTrue("应当发生过退避等待", waits.isNotEmpty())
    }

    @Test
    fun `5xx 重试耗尽后返回失败而不是抛异常`() {
        // MKCOL 与 PUT 各自最多 1+3 次尝试，多备几个避免队列空导致等待超时
        repeat(10) {
            server.enqueue(MockResponse().setResponseCode(503))
        }
        val waits = ArrayList<Long>()
        val result = client(sleeper = { waits.add(it) }).upload("{}".toByteArray())

        // MKCOL 也走重试，因此这里断言最终是失败态且等待确实发生
        assertTrue(result is PutResult.Failed)
        assertTrue(waits.isNotEmpty())
    }

    @Test
    fun `探测连通性 404 视为可用`() {
        server.enqueue(MockResponse().setResponseCode(404))

        val error = client().test()

        assertNull(error)
    }

    @Test
    fun `探测连通性鉴权失败给出可读原因`() {
        server.enqueue(MockResponse().setResponseCode(403))

        val error = client().test()

        assertNotNull(error)
        assertTrue(error!!.contains("鉴权失败"))
    }

    @Test
    fun `请求带 Basic 认证头`() {
        server.enqueue(MockResponse().setResponseCode(404))

        client().test()

        val request = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull(request)
        assertTrue(request!!.getHeader("Authorization")!!.startsWith("Basic "))
    }
}
