package com.ggumtak.focuskeeper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SendDiagnosticsTest {
    @Test fun allowListMatchesWholeDescriptionsOnly() {
        for (word in listOf("보내기", "전송", "제출", "마이크", "음성", "중지", "Send", "Submit",
            "Stop", "Mic", "Voice", "Live", "추가", "더보기")) {
            assertEquals(word, SendDiagnostics.description(word))
        }
        assertEquals("설명 없음", SendDiagnostics.description(null))
        for (value in listOf("Send to someone", "보내기 비밀", "Send\nprivate", "메시지 보내기",
            "Private message", "Submit confidential text", "이름", "Cancel", "Live123")) {
            assertEquals("설명 있음", SendDiagnostics.description(value))
        }
    }

    @Test fun onlyBoundedClassNamesReachReports() {
        assertEquals("android.widget.Button", SendDiagnostics.className("android.widget.Button"))
        assertEquals("?", SendDiagnostics.className("Free text\nsecond line"))
        assertEquals("?", SendDiagnostics.className("a".repeat(500)))
        val target = SendTarget(SendMatch.ID, BoxBounds(1, 2, 3, 4), "Private text", "tag")
        assertEquals("ID ? #웹·태그 [1,2][3,4]", target.summary())
    }

    @Test fun compactRowsNeverIncludeThePackageOrFreeFormTestTags() {
        val bounds = BoxBounds(820, 2100, 955, 2240)
        val row = SendDiagnostics.control("android.widget.ImageButton", "chat.pkg:id/submit_prompt", "chat.pkg",
            "Private description", bounds, false)
        assertEquals("ImageButton #submit_prompt 설명 있음 [820,2100][955,2240] enabled=0", row)
        val other = SendDiagnostics.control("android.view.View", "Private test tag", "chat.pkg", "Send", bounds, true)
        assertFalse(other.contains("Private"))
        assertTrue(other.contains("Send"))
        for (id in listOf("something:id/John_Smith", "x.chat.pkg:id/John_Smith", "chat.pkg.x:id/John_Smith", ":id/John_Smith"))
            assertEquals("웹·태그", SendDiagnostics.idName(id, "chat.pkg"))
        assertEquals("웹·태그", SendDiagnostics.idName(":id/John_Smith", ""))
        assertEquals("웹·태그", SendDiagnostics.idName("chat.pkg:id/send", null))
        assertEquals("-", SendDiagnostics.idName("chat.pkg:id/chat with John", "chat.pkg"))
        assertEquals(12, SendDiagnostics.nearby(generateSequence { row }).lines().size)
    }

    @Test fun identicalFileLogReasonsAreThrottledIndependently() {
        val log = SkipLogLimit()
        assertTrue(log.allow("없음", 0))
        repeat(26) { assertFalse(log.allow("없음", it * 1000L)) }
        assertTrue(log.allow("중지", 29_999))
        assertTrue(log.allow("없음", 30_000))
    }
}
