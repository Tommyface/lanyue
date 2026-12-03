package io.lanread.app

import io.lanread.app.source.ReplaceEngine
import io.lanread.app.source.ReplaceRuleParser
import io.lanread.app.source.ActiveReplaceRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplaceRuleTest {

    @Test
    fun `parse legado json array with modern and legacy flags`() {
        val text = """
            [
              {"name":"r1","group":"g","pattern":"\\\\s+","replacement":"","isRegex":true,"enabled":true,"sortNumber":1},
              {"name":"r2","pattern":"abc","replacement":"xyz","regex":true,"unknownField":"ignored"},
              {"name":"r3","pattern":"bad","replacement":"x"}
            ]
        """.trimIndent()
        val rules = ReplaceRuleParser.parseText(text)
        assertEquals(3, rules.size)
        assertTrue(rules[0].effectiveIsRegex)
        assertTrue(rules[1].effectiveIsRegex)      // legacy "regex" flag honored
        assertFalse(rules[2].effectiveIsRegex)
    }

    @Test
    fun `parse tolerates garbage and single object`() {
        assertEquals(0, ReplaceRuleParser.parseText("not json").size)
        val one = ReplaceRuleParser.parseText("""{"name":"a","pattern":"b"}""")
        assertEquals(1, one.size)
        assertEquals("b", one[0].pattern)
    }

    @Test
    fun `export is legado round-trip compatible`() {
        val src = """
            [{"name":"r1","pattern":"a","replacement":"b","isRegex":false,"enabled":true,"sortNumber":2}]
        """.trimIndent()
        val rules = ReplaceRuleParser.parseText(src)
        val out = ReplaceRuleParser.export(rules)
        val back = ReplaceRuleParser.parseText(out)
        assertEquals(1, back.size)
        assertEquals("r1", back[0].name)
        assertEquals("a", back[0].pattern)
        assertEquals("b", back[0].replacement)
        assertFalse(back[0].effectiveIsRegex)
        assertEquals(2, back[0].sortNumber)
        assertFalse(out.contains("\"regex\""))   // legacy alias normalized out
    }

    @Test
    fun `engine applies plain and regex chain in order`() {
        val rules = listOf(
            ActiveReplaceRule("[广告]", "", "", false),
            ActiveReplaceRule("""\d{4}-\d{2}-\d{2}""", "DATE", "", true)
        )
        val content = "正文开始[广告]日期 2024-01-01 结束[广告]"
        val out = ReplaceEngine.apply(content, rules, "https://src.example.com", "示例源")
        assertEquals("正文开始日期 DATE 结束", out)
    }

    @Test
    fun `engine skips invalid regex silently`() {
        val rules = listOf(ActiveReplaceRule("[unclosed", "x", "", true))
        val content = "keep[unclosed"
        assertEquals(content, ReplaceEngine.apply(content, rules, "", ""))
    }

    @Test
    fun `scope filter include exclude`() {
        assertTrue(ReplaceEngine.ruleApplies("", "https://a.com", "A"))
        assertTrue(ReplaceEngine.ruleApplies("A||B", "https://a.com", "A"))
        assertFalse(ReplaceEngine.ruleApplies("A||B", "https://c.com", "C"))
        assertTrue(ReplaceEngine.ruleApplies("!B", "https://a.com", "A"))
        assertFalse(ReplaceEngine.ruleApplies("!A", "https://a.com", "A"))
    }
}
