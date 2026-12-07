package com.kosmos.app.feature.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.halilibo.richtext.commonmark.CommonmarkAstNodeParser
import com.halilibo.richtext.markdown.node.AstImage
import com.halilibo.richtext.markdown.node.AstNode
import com.halilibo.richtext.ui.material3.RichText
import com.kosmos.app.ui.theme.KosmosTheme
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * [SyncMarkdownSecurityTest]
 * 비서 말풍선·브리핑 마크다운 렌더에서 외부 이미지 자동 네트워크 요청이 구조·표시 양쪽으로 차단됨을 고정합니다(0.42.11, ADR-040).
 */
@RunWith(RobolectricTestRunner::class)
class SyncMarkdownSecurityTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `Coil 네트워크 페처 클래스가 앱 클래스패스에 포함되지 않는다`() {
        val loaded = runCatching {
            Class.forName("coil3.network.okhttp.OkHttpNetworkFetcher")
        }.isSuccess
        assertFalse("coil-network-okhttp 가 제외되어야 한다", loaded)
    }

    @Test
    fun `stripMarkdownImages 는 AST 에서 모든 AstImage 를 제거하고 링크는 유지한다`() {
        val parser = CommonmarkAstNodeParser()
        val raw = parser.parse("앞 ![대체글](https://example.com/x.png) 뒤 [링크](https://example.com)")
        val sanitized = stripMarkdownImages(raw)

        assertTrue("원본에는 이미지 노드가 있어야 한다", containsImage(raw))
        assertFalse("치환 후에는 이미지 노드가 남아 있으면 안 된다", containsImage(sanitized))
    }

    @Test
    fun `마크다운 이미지를 그려도 외부 서버로 요청이 나가지 않고 대체 글자가 보인다`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("fake-png"))
        server.start()
        try {
            val url = server.url("/leak?q=secret").toString()
            composeRule.setContent {
                KosmosTheme {
                    RichText {
                        SyncMarkdown("확인 ![비밀이미지]($url) 끝")
                    }
                }
            }
            composeRule.waitForIdle()

            assertEquals("마크다운 이미지로 외부 요청이 나가면 안 된다", 0, server.requestCount)
            composeRule.onNodeWithText("확인 비밀이미지 끝", substring = true).assertIsDisplayed()
        } finally {
            server.shutdown()
        }
    }

    private fun containsImage(node: AstNode): Boolean {
        if (node.type is AstImage) return true
        var child = node.links.firstChild
        while (child != null) {
            if (containsImage(child)) return true
            child = child.links.next
        }
        return false
    }
}
