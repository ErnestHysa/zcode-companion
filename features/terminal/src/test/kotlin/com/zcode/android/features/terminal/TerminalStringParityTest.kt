package com.zcode.android.features.terminal

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * VC61-G04: every string/plurals key in values/strings.xml must exist in values-zh-rCN/strings.xml.
 */
class TerminalStringParityTest {
    @Test
    fun `en and zh-rCN string keys match`() {
        val en = extractKeys(File("src/main/res/values/strings.xml"))
        val zh = extractKeys(File("src/main/res/values-zh-rCN/strings.xml"))
        assertEquals("missing in zh-rCN: ${en - zh}; extra in zh-rCN: ${zh - en}", en, zh)
    }

    private fun extractKeys(file: File): Set<String> {
        val text = file.readText()
        return Regex("""<(?:string|plurals)\s+name="([^"]+)"""").findAll(text).map { it.groupValues[1] }.toSet()
    }
}
