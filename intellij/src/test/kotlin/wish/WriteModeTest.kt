package wish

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
}
