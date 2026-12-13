package cn.pokebox.droidsdr.core.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * 网页控制鉴权。
 *
 * 三种凭据（Basic / X-Api-Key / ?api_key=）指向同一份口令，
 * 任一条走通就放行；没设凭据时一律放行。
 */
class WebAuthTest {

    private val cred = "admin" to "s3cret"
    private val key = Base64.getEncoder().encodeToString("admin:s3cret".toByteArray())

    @Test
    fun `没设账号密码时放行`() {
        assertFalse(WebAuth.enabled(null))
        assertFalse(WebAuth.enabled("" to ""))
        assertFalse(WebAuth.enabled("admin" to ""))   // 只填用户名不算启用
        assertTrue(WebAuth.allows(null, emptyMap(), emptyMap()))
        assertTrue(WebAuth.allows("" to "", emptyMap(), emptyMap()))
    }

    @Test
    fun `Basic 头正确才放行`() {
        assertTrue(WebAuth.allows(cred, mapOf("authorization" to "Basic $key"), emptyMap()))
        assertTrue(WebAuth.allows(cred, mapOf("authorization" to "basic $key"), emptyMap()))
        assertFalse(WebAuth.allows(cred, mapOf("authorization" to "Basic " + Base64.getEncoder()
            .encodeToString("admin:wrong".toByteArray())), emptyMap()))
        assertFalse(WebAuth.allows(cred, emptyMap(), emptyMap()))
    }

    @Test
    fun `X-Api-Key 供脚本使用`() {
        assertTrue(WebAuth.allows(cred, mapOf("x-api-key" to key), emptyMap()))
        assertFalse(WebAuth.allows(cred, mapOf("x-api-key" to "nope"), emptyMap()))
    }

    @Test
    fun `查询参数 api_key 供浏览器和简单脚本使用`() {
        assertTrue(WebAuth.allows(cred, emptyMap(), mapOf("api_key" to key)))
        assertFalse(WebAuth.allows(cred, emptyMap(), mapOf("api_key" to "nope")))
    }

    @Test
    fun `期望的 key 与 Basic 里的一致`() {
        assertEquals(key, WebAuth.expectedKey(cred))
        assertEquals(cred, WebAuth.decodeBasic("Basic $key"))
    }

    @Test
    fun `长度不同的口令不算通过`() {
        assertFalse(WebAuth.sameSecret("abc", "abcd"))
        assertFalse(WebAuth.sameSecret("", "x"))
        assertTrue(WebAuth.sameSecret("abc", "abc"))
    }
}
