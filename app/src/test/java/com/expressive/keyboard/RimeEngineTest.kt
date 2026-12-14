package com.expressive.keyboard

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RimeEngineTest {
    @get:Rule val tmp = TemporaryFolder()

    /** null — запись-каталог. */
    private fun zipOf(vararg entries: Pair<String, String?>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { z ->
            for ((name, body) in entries) {
                z.putNextEntry(ZipEntry(name))
                if (body != null) z.write(body.toByteArray())
                z.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    @Test
    fun zipRootDetectsSingleWrapperFolder() {
        assertEquals("rime-ice/", RimeLogic.zipRoot(listOf("rime-ice/", "rime-ice/default.yaml", "rime-ice/lua/a.lua", "__MACOSX/x")))
        assertEquals("", RimeLogic.zipRoot(listOf("default.yaml", "lua/", "lua/a.lua")))
        assertEquals("", RimeLogic.zipRoot(listOf("a/default.yaml", "b/rime_ice.schema.yaml")))
    }

    @Test
    fun extractStripsWrapperAndBlocksZipSlip() {
        val zip = zipOf(
            "rime-ice/" to null,
            "rime-ice/default.yaml" to "config_version: '1'",
            "rime-ice/rime_ice.schema.yaml" to "schema: {}",
            "rime-ice/lua/date_translator.lua" to "return {}",
            "rime-ice/../evil.txt" to "x"
        )
        val dest = File(tmp.root, "shared")
        val n = RimeLogic.extractZip({ ByteArrayInputStream(zip) }, dest)
        assertEquals(3, n)
        assertTrue(File(dest, "default.yaml").isFile)
        assertTrue(File(dest, "rime_ice.schema.yaml").isFile)
        assertEquals("return {}", File(dest, "lua/date_translator.lua").readText())
        assertFalse(File(tmp.root, "evil.txt").exists())
        assertFalse(File(dest, "rime-ice").exists())
    }

    @Test
    fun extractFlatArchiveKeepsLayout() {
        val zip = zipOf("default.yaml" to "a", "cn_dicts/" to null, "cn_dicts/base.dict.yaml" to "b", "opencc/emoji.json" to "{}")
        val dest = File(tmp.root, "flat")
        assertEquals(3, RimeLogic.extractZip({ ByteArrayInputStream(zip) }, dest))
        assertEquals("b", File(dest, "cn_dicts/base.dict.yaml").readText())
        assertTrue(File(dest, "opencc/emoji.json").isFile)
    }

    @Test
    fun relativeEntrySkipsDirectoriesAndTraversal() {
        assertNull(RimeLogic.relativeEntry("lua/", ""))
        assertNull(RimeLogic.relativeEntry("__MACOSX/._default.yaml", ""))
        assertNull(RimeLogic.relativeEntry("w/../../etc/passwd", "w/"))
        assertEquals("lua/a.lua", RimeLogic.relativeEntry("w/lua/a.lua", "w/"))
    }

    @Test
    fun defaultCustomYamlMatchesSpec() {
        assertEquals(
            "patch:\n  menu/page_size: 10\n  schema_list:\n    - schema: rime_ice\n",
            RimeLogic.defaultCustomYaml()
        )
        assertTrue(RimeLogic.defaultCustomYaml("double_pinyin_flypy").contains("- schema: double_pinyin_flypy\n"))
        // мусор вместо id схемы не попадает в YAML
        assertTrue(RimeLogic.defaultCustomYaml("evil\n  - x").endsWith("- schema: rime_ice\n"))
        assertEquals("rime_ice", RimeLogic.sanitizeSchema(null))
    }

    @Test
    fun installationYamlQuotesSyncDir() {
        assertEquals("sync_dir: \"/data/user/0/x/files/rime/sync\"\n", RimeLogic.installationYaml("/data/user/0/x/files/rime/sync"))
    }

    @Test
    fun keysymMappingForPrintableAscii() {
        assertEquals(0x61, RimeLogic.keysymFor('a'))
        assertEquals(0x5a, RimeLogic.keysymFor('Z'))
        assertEquals(0x27, RimeLogic.keysymFor('\''))
        assertEquals(0x2c, RimeLogic.keysymFor(','))
        assertEquals(0x20, RimeLogic.keysymFor(' '))
        assertEquals(0x7e, RimeLogic.keysymFor('~'))
        assertNull(RimeLogic.keysymFor('中'))
        assertNull(RimeLogic.keysymFor('\n'))
        assertEquals(0xff08, RimeLogic.XK_BACKSPACE)
        assertEquals(0xff0d, RimeLogic.XK_RETURN)
    }

    @Test
    fun parsesContextWithEmojiAndEscapes() {
        val json = """{"preedit":"ni hao","commitTextPreview":"你好","selStart":0,"selEnd":6,"cursorPos":6,"isComposing":true,"highlighted":0,"input":"nihao","candidates":[{"text":"你好","comment":""},{"text":"😊","comment":"微笑 \"q\""},{"text":"🔥","comment":"a\\b\nc"}]}"""
        val ctx = RimeLogic.parseContext(json)!!
        assertEquals("ni hao", ctx.preedit)
        assertEquals("你好", ctx.commitTextPreview)
        assertEquals(6, ctx.cursorPos)
        assertTrue(ctx.isComposing)
        assertEquals("nihao", ctx.input)
        assertEquals(3, ctx.candidates.size)
        assertEquals("😊", ctx.candidates[1].text)
        assertEquals("微笑 \"q\"", ctx.candidates[1].comment)
        assertEquals("🔥", ctx.candidates[2].text)
        assertEquals(2, ctx.candidates[2].text.length) // суррогатная пара UTF-16
        assertEquals("a\\b\nc", ctx.candidates[2].comment)
    }

    @Test
    fun parseContextHandlesNullPreviewAndGarbage() {
        val ctx = RimeLogic.parseContext("""{"preedit":"","commitTextPreview":null,"isComposing":false,"candidates":[]}""")!!
        assertNull(ctx.commitTextPreview)
        assertFalse(ctx.isComposing)
        assertNull(RimeLogic.parseContext("""{"preedit":"""))
        assertNull(RimeLogic.parseContext(""))
        assertNull(RimeLogic.parseContext("[1,2]"))
    }

    @Test
    fun stepFromCommitWithoutContext() {
        val step = RimeLogic.toStep("你好", null, handled = true)
        assertEquals("你好", step.committed)
        assertFalse(step.isComposing)
        assertTrue(step.candidates.isEmpty())
        assertNull(RimeLogic.toStep("", null, handled = false).committed)
    }

    @Test
    fun parsesSchemaPairs() {
        assertEquals("rime_ice" to "雾凇拼音", RimeLogic.parseSchemaPair("rime_ice\t雾凇拼音"))
        assertEquals("t9" to "t9", RimeLogic.parseSchemaPair("t9"))
        assertNull(RimeLogic.parseSchemaPair(""))
    }

    @Test
    fun fallsBackToBuiltInPinyinUntilReady() {
        assertFalse(RimeLogic.shouldUseRime(useRime = true, composer = Composer.PINYIN, ready = false))
        assertTrue(RimeLogic.shouldUseRime(useRime = true, composer = Composer.PINYIN, ready = true))
        assertFalse(RimeLogic.shouldUseRime(useRime = false, composer = Composer.PINYIN, ready = true))
        assertFalse(RimeLogic.shouldUseRime(useRime = true, composer = Composer.KANA, ready = true))
        assertFalse(RimeLogic.shouldUseRime(useRime = true, composer = Composer.PINYIN, ready = true, incognito = true))
    }

    @Test
    fun extractionStampFollowsAssetVersion() {
        assertEquals(RimeLogic.extractionStamp("abc"), RimeLogic.extractionStamp("abc"))
        assertNotEquals(RimeLogic.extractionStamp("abc"), RimeLogic.extractionStamp("abd"))
    }
}
