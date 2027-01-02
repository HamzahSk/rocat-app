package app.rocat.scripting.api

import app.rocat.scripting.api.model.Script
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineDetectionTest {

    @Test
    fun `legacy template script stays on rhino`() {
        val source = """
            // ==UserScript==
            // @name Anichin
            // ==/UserScript==
            function onLaunch() {
                RoCat.render([{ type: "input", id: "q", hint: "Cari..." }]);
            }
            function doSearch(inputs) {
                var res = fetch("https://example.com/?q=" + inputs.q);
                RoCatUI.log(res.text());
            }
        """.trimIndent()
        assertEquals(ScriptEngineKind.LEGACY, EngineDetection.detect(source))
        assertFalse(EngineDetection.isModule(source))
    }

    @Test
    fun `modern syntax routes to quickjs`() {
        assertEquals(
            ScriptEngineKind.MODERN,
            EngineDetection.detect("async function main() { await fetchAsync('https://x'); }"),
        )
        assertEquals(
            ScriptEngineKind.MODERN,
            EngineDetection.detect("class Foo { bar() { return this.x?.y ?? 1; } }"),
        )
        assertEquals(
            ScriptEngineKind.MODERN,
            EngineDetection.detect("const v = obj?.deep?.value ?? 'fallback';"),
        )
        assertEquals(
            ScriptEngineKind.MODERN,
            EngineDetection.detect("import crypto from 'crypto';\nreturns(crypto.randomUUID());"),
        )
        assertTrue(EngineDetection.isModule("import crypto from 'crypto';"))
        assertTrue(EngineDetection.isModule("export const x = 1;"))
    }

    @Test
    fun `engine metadata wins over syntax`() {
        assertEquals(
            ScriptEngineKind.LEGACY,
            EngineDetection.detect("// @engine rhino\nconst v = a?.b;"),
        )
        assertEquals(
            ScriptEngineKind.MODERN,
            EngineDetection.detect("// @engine quickjs\nfunction onLaunch() {}"),
        )
        assertEquals(
            ScriptEngineKind.MODERN,
            EngineDetection.detect("// @engine modern\nfunction onLaunch() {}"),
        )
        assertEquals(
            ScriptEngineKind.LEGACY,
            EngineDetection.detect("// @engine legacy\nasync function main() {}"),
        )
    }

    @Test
    fun `modern tokens inside strings and comments do not reroute`() {
        val source = """
            // contoh: a?.b ?? c, async function main() {}
            function onLaunch() {
                RoCatUI.log("class Foo { await x?.y }");
                RoCatUI.log('import x from "y"');
            }
        """.trimIndent()
        assertEquals(ScriptEngineKind.LEGACY, EngineDetection.detect(source))
    }

    @Test
    fun `packages always route to quickjs even with rhino tag or legacy syntax`() {
        val pkg = Script(
            id = "pkg",
            name = "Pkg",
            source = "// @engine rhino\nfunction onLaunch() {}",
            files = mapOf(
                "manifest.json" to "{}",
                "main.js" to "// @engine rhino\nfunction onLaunch() {}",
            ),
        )
        assertEquals(ScriptEngineKind.MODERN, EngineDetection.detect(pkg))

        val single = Script(
            id = "single",
            name = "Single",
            source = "// @engine rhino\nfunction onLaunch() {}",
        )
        assertEquals(ScriptEngineKind.LEGACY, EngineDetection.detect(single))
    }
}
