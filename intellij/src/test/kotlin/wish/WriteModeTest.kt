package wish

import com.intellij.application.options.CodeStyle
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class WriteModeTest : BasePlatformTestCase() {
    private val src = """
        class A {
          void f() {
            // check it
            a();
            // pay
            b();
          }
          void g() {
            // other
            c();
          }
        }
    """.trimIndent() + "\n"

    private fun region(from: String, to: String, text: String, zoom: Int) =
        PseudoRegion(src.indexOf(from), src.indexOf(to, src.indexOf(from)) + to.length, text, zoom = zoom)

    /** The sample as pseudocode, opened down to [zoom] (0 classes, 1 methods, 2 steps, 3 code). */
    private fun open(zoom: Int, text: String = src) {
        myFixture.configureByText("A.java", text)
        applyPseudo(myFixture.editor, listOf(
            region("class A", "A {", "class A", DETAIL),
            region("class A", "}\n", "class A: does a", 0).copy(end = text.lastIndexOf('}') + 1),
            region("void f", "  }", "f(): does f", 1),
            region("void f", "f() {", "f()", DETAIL),
            region("// check", "a();", "check it", 2),
            region("// pay", "b();", "pay", 2),
            region("void g", "  }", "g(): does g", 1),
            region("void g", "g() {", "g()", DETAIL),
            region("// other", "c();", "other", 2),
        ))
        myFixture.editor.getUserData(PSEUDO)!!.zoomTo(zoom)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    private val pseudo get() = myFixture.editor.getUserData(PSEUDO)!!

    /** Placeholders of the zoom-level folds that are open. */
    private fun opened() = pseudo.regions.filter { (r, p) -> !p.detail && r.isExpanded }.map { it.value.placeholder }

    private fun caretAt(text: String) = assertEquals(src.indexOf(text), myFixture.editor.caretModel.offset)

    fun testExpandRegionOpensTheLineOneLevelAndMovesTheCaretInside() {
        open(0)
        myFixture.editor.caretModel.moveToOffset(0)
        myFixture.performEditorAction("ExpandRegion")
        assertEquals(listOf("class A: does a"), opened())
        caretAt("void f")
        myFixture.performEditorAction("ExpandRegion")
        assertEquals(listOf("class A: does a", "f(): does f"), opened())
        caretAt("// check")
    }

    fun testCollapseRegionFoldsTheInnermostOpenLevelAndPutsTheCaretOnItsLine() {
        open(2)
        myFixture.editor.caretModel.moveToOffset(src.indexOf("// pay"))
        myFixture.performEditorAction("CollapseRegion")
        assertEquals(listOf("class A: does a", "g(): does g"), opened())
        caretAt("void f")
        myFixture.performEditorAction("CollapseRegion")
        assertEquals(listOf("g(): does g"), opened())
    }

    fun testCollapseAllExpandAllAndLevelsLeaveDetailFoldsFolded() {
        open(1)
        myFixture.performEditorAction("CollapseAllRegions")
        assertEquals(emptyList<String>(), opened())
        myFixture.performEditorAction("ExpandAllRegions")
        assertEquals(listOf("class A: does a", "f(): does f", "check it", "pay", "g(): does g", "other"), opened())
        assertTrue(pseudo.regions.filter { it.value.detail }.none { it.key.isExpanded })
        myFixture.performEditorAction("ExpandAllToLevel1")
        assertEquals(listOf("class A: does a"), opened())
        myFixture.performEditorAction("ExpandAllToLevel2")
        assertEquals(listOf("class A: does a", "f(): does f", "g(): does g"), opened())
        myFixture.performEditorAction("ExpandAllToLevel3")
        assertEquals(6, opened().size)
    }

    fun testZoomKeysFoldNormallyWhenNotShownAsPseudocode() {
        myFixture.configureByText("A.java", src)
        assertFalse(pseudoActive(myFixture.editor))
        myFixture.editor.caretModel.moveToOffset(src.indexOf("a();"))
        myFixture.performEditorAction("CollapseRegion")
        assertFalse(pseudoActive(myFixture.editor))
    }

    // ---- write mode ----

    private val written = """
        class A {
          // cancel(id) → void: cancels it
          void cancel(int id) {
            // check it
            a();
            // pay
            b();
          }

          // refund it
          void refund() {
          }
        }
    """.trimIndent() + "\n"

    /** [text] shown as pseudocode, one fold per `from`..`to` (inclusive) marker pair, at [zoom] (DETAIL: a heading). */
    private fun fold(text: String, zoom: Int, vararg folds: Triple<String, String, Int>) {
        myFixture.configureByText("A.java", text)
        applyPseudo(myFixture.editor, listOf(PseudoRegion(0, text.length, "class A", zoom = 0)) + folds.map { (from, to, z) ->
            val start = text.indexOf(from)
            PseudoRegion(start, text.indexOf(to, start) + to.length, from, zoom = z)
        })
        pseudo.zoomTo(zoom)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    private fun foldWritten(zoom: Int) = fold(written, zoom,
        Triple("// cancel", "  }", 1), Triple("// cancel", "{", DETAIL),
        Triple("// check it", "a();", 2), Triple("// pay", "b();", 2),
        Triple("// refund it", "  }", 1))

    private val text get() = myFixture.editor.document.text

    private fun lineOf(marker: String) = myFixture.editor.document.getLineNumber(text.indexOf(marker))

    fun testEnterBelowAStepWritesASiblingStep() {
        foldWritten(2)
        assertNotNull(writeBelow(myFixture.editor, lineOf("// check it"), "  log it "))
        assertEquals(written.replace("    a();\n", "    a();\n    // log it\n"), text)
        assertEquals(true, myFixture.editor.getUserData(WRITING))
    }

    fun testEnterBelowAMethodWritesAMethodWishAfterIt() {
        foldWritten(1)
        val at = writeBelow(myFixture.editor, lineOf("// cancel"), "free text")
        assertEquals(text.indexOf("free text"), at)
        assertEquals(written.replace("  }\n\n  // refund", "  }\n\n  // free text\n\n  // refund"), text)
    }

    fun testEnterOnTheSignatureOfAnOpenMethodAlsoWritesBelowTheMethod() {
        foldWritten(2)
        assertNotNull(writeBelow(myFixture.editor, lineOf("void cancel(int id) {"), "free text"))
        assertTrue(text.contains("  }\n\n  // free text\n\n  // refund"))
        assertNull("not on a step or method", writeBelow(myFixture.editor, lineOf("class A"), "x"))
    }

    fun testTabAndShiftTabChangeAStepsDepth() {
        foldWritten(2)
        val line = lineOf("// pay")
        assertTrue(shiftLine(myFixture.editor, line, 1))
        assertEquals(written.replace("    // pay", "    //   pay"), text)
        assertTrue(shiftLine(myFixture.editor, line, 1))
        assertEquals(written.replace("    // pay", "    //     pay"), text)
        assertTrue(shiftLine(myFixture.editor, line, -1))
        assertTrue(shiftLine(myFixture.editor, line, -1))
        assertEquals(written, text)
    }

    fun testTabStopsAtDepthThree() {
        foldWritten(2)
        val line = lineOf("// pay")
        repeat(5) { shiftLine(myFixture.editor, line, 1) }
        assertEquals(written.replace("    // pay", "    //" + " ".repeat(7) + "pay"), text)
    }

    fun testShiftTabOnATopLevelStepLeavesTheMethodAsAMethodWish() {
        foldWritten(2)
        assertTrue(shiftLine(myFixture.editor, lineOf("// pay"), -1))
        assertEquals(written.replace("    // pay\n", "").replace("  }\n\n  // refund", "  }\n\n  // pay\n\n  // refund"), text)
    }

    fun testTabOnAMethodsFirstStepDoesNothingButStaysOurs() {
        foldWritten(2)
        assertTrue(shiftLine(myFixture.editor, lineOf("// check it"), 1))
        assertEquals(written, text)
        assertEquals(null, myFixture.editor.getUserData(WRITING))
    }

    fun testTabOnAMethodWishMakesItTheLastStepOfTheMethodAbove() {
        foldWritten(1)
        assertTrue(shiftLine(myFixture.editor, lineOf("// refund it"), 1))
        assertEquals(written.replace("  // refund it\n", "").replace("    b();\n", "    b();\n    // refund it\n"), text)
    }

    fun testShiftTabOnAMethodWishIsTheNormalKey() {
        foldWritten(1)
        assertFalse(shiftLine(myFixture.editor, lineOf("// refund it"), -1))
        assertEquals(written, text)
    }

    fun testAMethodWishMovedIntoAnEmptyMethodIndentsOneLevelDeeper() {
        val src = "class A {\n  void a() {\n  }\n\n  // do b\n  void b() {\n  }\n}\n"
        fold(src, 1, Triple("void a", "  }", 1), Triple("// do b", "  }", 1))
        assertTrue(shiftLine(myFixture.editor, lineOf("// do b"), 1))
        val unit = " ".repeat(CodeStyle.getIndentOptions(myFixture.file).INDENT_SIZE)
        assertEquals("class A {\n  void a() {\n  $unit// do b\n  }\n\n  void b() {\n  }\n}\n", text)
    }

    fun testAMethodWishMovedIntoAOneLineMethodOpensItsBraces() {
        val src = "class A {\n  void a() {}\n\n  // do b\n  void b() {\n  }\n}\n"
        fold(src, 1, Triple("void a", "}", 1), Triple("// do b", "  }", 1))
        assertTrue(shiftLine(myFixture.editor, lineOf("// do b"), 1))
        val unit = " ".repeat(CodeStyle.getIndentOptions(myFixture.file).INDENT_SIZE)
        assertEquals("class A {\n  void a() {\n  $unit// do b\n  }\n\n  void b() {\n  }\n}\n", text)
    }

    fun testTabOnCodeOrAnotherLineIsNotOurs() {
        val src = "class A {\n  void f() {\n    a();\n  }\n}\n"
        fold(src, 2, Triple("void f", "  }", 1), Triple("a();", "a();", 2))
        assertFalse("a step of code, not one you wrote", shiftLine(myFixture.editor, lineOf("a();"), 1))
        assertFalse(shiftLine(myFixture.editor, lineOf("class A"), 1))
        assertEquals(src, text)
    }

    fun testEnterAndTabAreNormalWhenNotShownAsPseudocode() {
        myFixture.configureByText("A.java", "class A {\n  void f() {<caret>}\n}\n")
        val lines = myFixture.editor.document.lineCount
        myFixture.performEditorAction("EditorEnter")
        assertTrue(myFixture.editor.document.lineCount > lines)
        val before = text
        myFixture.performEditorAction("EditorTab")
        assertTrue(text.length > before.length)
        assertFalse(pseudoActive(myFixture.editor))
    }
}
