package wish

import com.google.gson.Gson
import java.io.File
import com.intellij.codeInsight.folding.CodeFoldingManager
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.FoldRegion
import com.intellij.ide.highlighter.JavaHighlightingColors
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.ex.FoldingListener
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.editor.markup.TextAttributes
import java.awt.Color
import java.awt.Font
import java.awt.Graphics
import java.awt.Rectangle
import com.intellij.openapi.editor.impl.EditorImpl
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.util.EnvironmentUtil
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Caret
import com.intellij.openapi.editor.actionSystem.EditorActionHandler

/**
 * `wishlang pseudo --json`: every fold in Document offsets, nested as zoom levels (class, then its
 * methods, then their steps) plus detail folds (imports, headings, fields, signatures). `tokens` are
 * `[start, end, kind]` spans of the placeholder, in its UTF-16 units.
 */
data class PseudoFile(val folds: List<PseudoFold> = emptyList())
data class PseudoFold(val start: Int = 0, val end: Int = 0, val placeholder: String = "", val zoom: Int = 0, val tokens: List<List<Any>> = emptyList())

data class Span(val start: Int, val end: Int, val kind: String)

/** A fold to add. All start collapsed: the file opens as one line per class, and each fold opens one level. */
data class PseudoRegion(val start: Int, val end: Int, val placeholder: String, val spans: List<Span> = emptyList(), val zoom: Int = 0) {
    /** Shorthand for code (a heading, fields, a signature), not a zoom level. */
    val detail get() = zoom >= DETAIL
}

/** The zoom the CLI gives a detail fold. */
const val DETAIL = 255

/** Outer folds first, so nested ones are added inside them. */
fun pseudoRegions(file: PseudoFile): List<PseudoRegion> =
    file.folds.filter { it.end > it.start }.sortedWith(compareBy({ it.start }, { -it.end })).map { f ->
        val spans = f.tokens.mapNotNull { t ->
            val s = (t.getOrNull(0) as? Number)?.toInt()
            val e = (t.getOrNull(1) as? Number)?.toInt()
            val k = t.getOrNull(2) as? String
            if (s != null && e != null && k != null && 0 <= s && s < e && e <= f.placeholder.length) Span(s, e, k) else null
        }
        PseudoRegion(f.start, f.end, f.placeholder, spans, f.zoom)
    }

/** The editor's Java colours for each kind of pseudocode word. */
private val COLORS: Map<String, TextAttributesKey> = mapOf(
    "keyword" to JavaHighlightingColors.KEYWORD,
    "method_decl" to JavaHighlightingColors.METHOD_DECLARATION_ATTRIBUTES,
    "method_call" to JavaHighlightingColors.METHOD_CALL_ATTRIBUTES,
    "parameter" to JavaHighlightingColors.PARAMETER_ATTRIBUTES,
    "field" to JavaHighlightingColors.INSTANCE_FINAL_FIELD_ATTRIBUTES,
    "constant" to JavaHighlightingColors.STATIC_FINAL_FIELD_ATTRIBUTES,
    "type" to JavaHighlightingColors.CLASS_NAME_ATTRIBUTES,
    "string" to JavaHighlightingColors.STRING,
    "number" to JavaHighlightingColors.NUMBER,
    "annotation" to JavaHighlightingColors.ANNOTATION_NAME_ATTRIBUTES,
    "operator" to JavaHighlightingColors.OPERATION_SIGN,
)

/** The placeholder cut into runs of one colour: `(text, key)`, key null for plain text. */
fun fragments(text: String, spans: List<Span>): List<Pair<String, TextAttributesKey?>> {
    val out = mutableListOf<Pair<String, TextAttributesKey?>>()
    var at = 0
    for (s in spans.sortedBy { it.start }) {
        if (s.start < at) continue
        if (s.start > at) out += text.substring(at, s.start) to null
        out += text.substring(s.start, s.end) to COLORS[s.kind]
        at = s.end
    }
    if (at < text.length) out += text.substring(at) to null
    return out
}

/**
 * Draws a collapsed fold's pseudocode like code: each word in the scheme's colour and font style for
 * what it is. The fold itself has an empty placeholder; this inlay sits at its end offset, because the
 * editor hides inlays at a collapsed fold's start, and an empty fold leaves its end at the same spot.
 */
private class PseudoRenderer(val region: FoldRegion, val text: String, val spans: List<Span>) : EditorCustomElementRenderer {
    private fun styled(editor: Editor): List<Triple<String, Font, Color>> {
        val scheme = editor.colorsScheme
        return fragments(text, spans).map { (t, key) ->
            val attrs = key?.let(scheme::getAttributes) ?: scheme.getAttributes(HighlighterColors.TEXT)
            val style = attrs?.fontType ?: Font.PLAIN
            Triple(t, scheme.getFont(EditorFontType.forJavaStyle(style)), attrs?.foregroundColor ?: scheme.defaultForeground)
        }
    }

    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        val editor = inlay.editor
        return maxOf(1, styled(editor).sumOf { (t, font, _) -> editor.contentComponent.getFontMetrics(font).stringWidth(t) })
    }

    override fun paint(inlay: Inlay<*>, g: Graphics, target: Rectangle, textAttributes: TextAttributes) {
        val editor = inlay.editor
        UISettings.setupAntialiasing(g)
        var x = target.x
        val y = target.y + editor.ascent
        for ((t, font, color) in styled(editor)) {
            g.font = font
            g.color = color
            g.drawString(t, x, y)
            x += g.getFontMetrics(font).stringWidth(t)
        }
    }
}

internal val PSEUDO = Key.create<Pseudo>("wish.pseudo")

/**
 * The pseudo folds of one editor, until toggled off. Lines a collapsed fold touches are guarded, so a
 * stray keystroke can't change code you are not looking at; fully expanded lines stay editable, and
 * the folds move with the edits.
 */
internal class Pseudo(val editor: Editor) : Disposable {
    /** Our fold regions and what each one reads as. */
    var regions: Map<FoldRegion, PseudoRegion> = emptyMap()
    /** The IDE's own folds that crossed ours (a code block's braces inside a step): rebuilt when we go. */
    var displaced = false
    private var inlays: List<Inlay<*>> = emptyList()
    private var guards: List<RangeMarker> = emptyList()

    /**
     * Clicking a heading (a class heading, a signature) folds back the class or method it heads: that
     * level's own gutter arrow is taken by the heading, which starts on the same line. Null for any other
     * fold, which a click opens.
     */
    fun zoomOutFrom(r: FoldRegion): FoldRegion? {
        if (regions[r]?.detail != true) return null
        return regions.entries.filter { (o, p) -> o !== r && !p.detail && o.isValid && o.isExpanded && o.startOffset == r.startOffset && r.endOffset <= o.endOffset }
            .minByOrNull { it.key.endOffset - it.key.startOffset }?.key
    }

    init {
        val later = { ApplicationManager.getApplication().invokeLater { if (!editor.isDisposed && editor.getUserData(PSEUDO) === this@Pseudo) refresh() } }
        editor.document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) { later() }
        }, this)
        (editor.foldingModel as? FoldingModelEx)?.addListener(object : FoldingListener {
            override fun onFoldProcessingEnd() { later() }
        }, this)
        watchCycles(editor, this)
        editor.addEditorMouseListener(object : EditorMouseListener {
            override fun mouseClicked(e: EditorMouseEvent) {
                val r = (e.inlay?.renderer as? PseudoRenderer)?.region ?: return
                if (r.isValid) editor.foldingModel.runBatchFoldingOperation { (zoomOutFrom(r) ?: r).isExpanded = (zoomOutFrom(r) == null) }
                e.consume()
            }
        }, this)
    }

    /** Our folds on screen on [line]: a collapsed fold is one screen line, whichever source line the caret is on. */
    fun onLine(line: Int): List<Map.Entry<FoldRegion, PseudoRegion>> {
        val doc = editor.document
        return visible().entries.filter { (r, _) -> doc.getLineNumber(r.startOffset) <= line && line <= doc.getLineNumber(r.endOffset) }
    }

    /** Zoom in on [line]: open its class, method or step one level and put the caret on the first line inside. */
    fun zoomIn(line: Int) {
        val doc = editor.document
        val r = onLine(line).filter { !it.value.detail }.minByOrNull { it.value.zoom }?.key ?: return
        editor.foldingModel.runBatchFoldingOperation { r.isExpanded = true }
        val inside = visible().entries.filter { (o, p) -> !p.detail && o !== r && r.startOffset <= o.startOffset && o.endOffset <= r.endOffset }.minByOrNull { it.key.startOffset }
        if (inside != null) return editor.caretModel.moveToOffset(inside.key.startOffset)
        val first = doc.getLineNumber(r.startOffset)
        val text = doc.charsSequence.subSequence(doc.getLineStartOffset(first), doc.getLineEndOffset(first))
        editor.caretModel.moveToOffset(doc.getLineStartOffset(first) + text.takeWhile { it == ' ' }.length)
    }

    /** Zoom out from [offset]: fold the innermost open class, method or step around it and put the caret on its line. */
    fun zoomOut(offset: Int) {
        val r = regions.entries.filter { (r, p) -> !p.detail && r.isValid && r.isExpanded && r.startOffset <= offset && offset <= r.endOffset }
            .minByOrNull { it.key.endOffset - it.key.startOffset }?.key ?: return
        editor.foldingModel.runBatchFoldingOperation { r.isExpanded = false }
        editor.caretModel.moveToOffset(r.startOffset)
    }

    /** The whole file at one zoom: 0 classes, 1 methods, 2 steps, 3 code. Detail folds stay as they are. */
    fun zoomTo(zoom: Int) {
        editor.foldingModel.runBatchFoldingOperation { regions.forEach { (r, p) -> if (r.isValid && !p.detail) r.isExpanded = p.zoom < zoom } }
    }

    /** Our collapsed folds that are not inside another collapsed fold: exactly the ones on screen. */
    fun visible(): Map<FoldRegion, PseudoRegion> {
        val collapsed = editor.foldingModel.allFoldRegions.filter { it.isValid && !it.isExpanded }
        return regions.filter { (r, _) ->
            r.isValid && !r.isExpanded && collapsed.none { o ->
                o !== r && o.startOffset <= r.startOffset && r.endOffset <= o.endOffset &&
                    // Same start: the longer one is the outer fold (a class around its heading).
                    (o.startOffset < r.startOffset || o.endOffset > r.endOffset)
            }
        }
    }

    /** One inlay per fold on screen, and a guard over every line one of them touches. */
    fun refresh() {
        inlays.forEach(Disposer::dispose)
        val doc = editor.document
        guards.forEach { if (it.isValid) doc.removeGuardedBlock(it) }
        val shown = visible()
        inlays = shown.mapNotNull { (r, p) -> editor.inlayModel.addInlineElement(r.endOffset, false, PseudoRenderer(r, p.placeholder, p.spans)) }
        guards = shown.keys.map { r ->
            doc.createGuardedBlock(doc.getLineStartOffset(doc.getLineNumber(r.startOffset)), doc.getLineEndOffset(doc.getLineNumber(r.endOffset))).apply {
                isGreedyToLeft = true
                isGreedyToRight = true
            }
        }
    }

    override fun dispose() {
        inlays.forEach(Disposer::dispose)
        guards.forEach { if (it.isValid) editor.document.removeGuardedBlock(it) }
        if (editor.isDisposed) return
        val live = regions.keys.filter { it.isValid }
        if (live.isNotEmpty()) editor.foldingModel.runBatchFoldingOperation { live.forEach(editor.foldingModel::removeFoldRegion) }
        if (displaced) editor.project?.let { CodeFoldingManager.getInstance(it).updateFoldRegions(editor) }
    }
}

private fun clear(editor: Editor) {
    editor.getUserData(PSEUDO)?.let { editor.putUserData(PSEUDO, null); Disposer.dispose(it) }
}

/** Does [o] cross the range without one containing the other, or cover exactly the same range? */
private fun clashes(o: FoldRegion, start: Int, end: Int): Boolean {
    val same = o.startOffset == start && o.endOffset == end
    val crosses = o.startOffset < end && start < o.endOffset &&
        !(o.startOffset <= start && end <= o.endOffset) && !(start <= o.startOffset && o.endOffset <= end)
    return same || crosses
}

/** Adds the regions, collapsed. The IDE's own folds that clash with one (it folds every `{}` block) make way. */
/** For tests: what clicking [region]'s line folds back, null when the click opens it. */
internal fun pseudoZoomOut(editor: Editor, region: FoldRegion): FoldRegion? = editor.getUserData(PSEUDO)?.zoomOutFrom(region)

internal fun pseudoActive(editor: Editor) = editor.getUserData(PSEUDO) != null

internal fun pseudoOff(editor: Editor) = clear(editor)

internal fun applyPseudo(editor: Editor, regions: List<PseudoRegion>) {
    clear(editor)
    val pseudo = Pseudo(editor)
    val added = linkedMapOf<FoldRegion, PseudoRegion>()
    val model = editor.foldingModel
    model.runBatchFoldingOperation {
        for (r in regions) {
            model.allFoldRegions.filter { it !in added && clashes(it, r.start, r.end) }.forEach {
                model.removeFoldRegion(it)
                pseudo.displaced = true
            }
            // Empty placeholder: the inlay draws the text, in colour.
            val region = model.addFoldRegion(r.start, r.end, "") ?: continue
            region.isExpanded = false
            added[region] = r
        }
    }
    pseudo.regions = added
    editor.putUserData(PSEUDO, pseudo)
    pseudo.refresh()
    // Goes with the editor; outside an EditorImpl (tests, previews) with the toggle or the next edit.
    (editor as? EditorImpl)?.let { Disposer.register(it.disposable, pseudo) }
}

private fun notify(project: Project?, message: String) =
    NotificationGroupManager.getInstance().getNotificationGroup("Wish").createNotification(message, NotificationType.WARNING).notify(project)

/**
 * Runs `wishlang pseudo --json -` on [text] in [dir], the file's folder, so the CLI sees whether the
 * file is in a wish project; null and a notification when it fails.
 */
private fun pseudoOf(project: Project?, text: String, dir: File?): PseudoFile? {
    val bin = wishBinary()
    if (!bin.canExecute()) {
        project?.let(::notifyMissing)
        return null
    }
    val p = ProcessBuilder(bin.path, "pseudo", "--json", "-").apply {
        environment().putAll(EnvironmentUtil.getEnvironmentMap())
        dir?.takeIf { it.isDirectory }?.let(::directory)
    }.start()
    p.outputStream.use { it.write(text.toByteArray()) }
    val out = p.inputStream.bufferedReader().readText()
    val err = p.errorStream.bufferedReader().readText()
    if (p.waitFor() != 0) {
        notify(project, "Pseudocode failed: ${err.trim().removePrefix("wishlang: ")}")
        return null
    }
    return Gson().fromJson(out, PseudoFile::class.java)
}

/** Editor and diff-viewer toggle: fold the open Java code into its pseudocode, or back. */
class ReadAsPseudocode : ToggleAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabledAndVisible = e.getData(CommonDataKeys.EDITOR) != null
    }

    override fun isSelected(e: AnActionEvent) = e.getData(CommonDataKeys.EDITOR)?.getUserData(PSEUDO) != null

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        if (!state) return clear(editor).also { editor.putUserData(WRITING, null) }
        refold(e.project, editor, 0)
    }
}

/** Reads [editor]'s document as pseudocode and shows it opened down to [zoom] (0 classes, 2 steps). */
internal fun refold(project: Project?, editor: Editor, zoom: Int) {
    val text = editor.document.text
    val stamp = editor.document.modificationStamp
    val dir = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getFile(editor.document)?.parent?.path?.let(::File)
    object : Task.Backgroundable(project, "Reading as pseudocode", true) {
        override fun run(indicator: ProgressIndicator) {
            val file = pseudoOf(project, text, dir) ?: return
            ApplicationManager.getApplication().invokeLater {
                if (editor.isDisposed || editor.document.modificationStamp != stamp) return@invokeLater
                applyPseudo(editor, pseudoRegions(file))
                editor.getUserData(PSEUDO)?.zoomTo(zoom)
            }
        }
    }.queue()
}

/** IntelliJ's own fold actions, read as zoom while the file shows as pseudocode; otherwise they fold as usual. */
internal abstract class ZoomKey(private val original: EditorActionHandler) : EditorActionHandler() {
    abstract fun zoom(p: Pseudo, editor: Editor)

    override fun isEnabledForCaret(editor: Editor, caret: Caret, ctx: DataContext?) = editor.getUserData(PSEUDO) != null || original.isEnabled(editor, caret, ctx)

    override fun doExecute(editor: Editor, caret: Caret?, ctx: DataContext?) {
        val p = editor.getUserData(PSEUDO) ?: return original.execute(editor, caret, ctx)
        zoom(p, editor)
    }
}

internal fun caretLine(e: Editor) = e.document.getLineNumber(e.caretModel.offset)

/** Expand: open the line under the caret one level. */
internal class ZoomIn(o: EditorActionHandler) : ZoomKey(o) { override fun zoom(p: Pseudo, editor: Editor) = p.zoomIn(caretLine(editor)) }
/** Collapse: fold the level the caret is in. */
internal class ZoomOut(o: EditorActionHandler) : ZoomKey(o) { override fun zoom(p: Pseudo, editor: Editor) = p.zoomOut(editor.caretModel.offset) }
/** Collapse all: classes only. */
internal class ZoomAllOut(o: EditorActionHandler) : ZoomKey(o) { override fun zoom(p: Pseudo, editor: Editor) = p.zoomTo(0) }
/** Expand all: all code. */
internal class ZoomAllIn(o: EditorActionHandler) : ZoomKey(o) { override fun zoom(p: Pseudo, editor: Editor) = p.zoomTo(3) }
/** Expand to level 1, 2, 3: methods, steps, code. */
internal class ZoomLevel1(o: EditorActionHandler) : ZoomKey(o) { override fun zoom(p: Pseudo, editor: Editor) = p.zoomTo(1) }
internal class ZoomLevel2(o: EditorActionHandler) : ZoomKey(o) { override fun zoom(p: Pseudo, editor: Editor) = p.zoomTo(2) }
internal class ZoomLevel3(o: EditorActionHandler) : ZoomKey(o) { override fun zoom(p: Pseudo, editor: Editor) = p.zoomTo(3) }
