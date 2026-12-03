package wish

import com.intellij.application.options.CodeStyle
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Caret
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.actionSystem.EditorActionHandler
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Key
import com.intellij.psi.PsiDocumentManager

/*
 * Write mode: while a file shows as pseudocode, `//` lines typed or moved here are wishes, and saving
 * starts a cycle in which Claude writes the code under them. A step is a `//` line in a method body
 * (`//   text` is an outcome of the step above it, two spaces per level); a method wish is a `//` line
 * between members. Only the `//` line moves: the next cycle moves the code with it.
 */

/** Set once this editor has started a cycle: when it finishes, the file is read as pseudocode again. */
internal val WRITING = Key.create<Boolean>("wish.writing")

/** Shows the result of a cycle started from [editor]: reloads the file and folds it as pseudocode, opened to its steps. */
internal fun watchCycles(editor: Editor, parent: Disposable) {
    editor.project?.messageBus?.connect(parent)?.subscribe(WishService.CHANGED, WishListener {
        if (editor.getUserData(WRITING) == true) ApplicationManager.getApplication().invokeLater {
            if (editor.isDisposed) return@invokeLater
            FileDocumentManager.getInstance().getFile(editor.document)?.refresh(false, false)
            refold(editor.project, editor, 2)
        }
    })
}

/**
 * The step or method shown on [line]: a collapsed step or method fold, or the signature of an open
 * method, which stands for the method. Null on other lines.
 */
internal fun Pseudo.lineAt(line: Int): Pair<FoldRegion, PseudoRegion>? {
    val on = onLine(line)
    on.firstOrNull { (_, p) -> !p.detail && p.zoom >= 1 }?.let { return it.toPair() }
    val head = on.firstOrNull { (_, p) -> p.detail } ?: return null
    val outer = zoomOutFrom(head.key) ?: return null
    return regions[outer]?.takeIf { it.zoom == 1 }?.let { outer to it }
}

private fun lineText(editor: Editor, line: Int) = editor.document.charsSequence.subSequence(editor.document.getLineStartOffset(line), editor.document.getLineEndOffset(line))

private fun indentOf(editor: Editor, offset: Int) = lineText(editor, editor.document.getLineNumber(offset)).takeWhile { it == ' ' || it == '\t' }.toString()

/** One level of indentation, as the project's code style has it. */
private fun indentUnit(editor: Editor): String {
    val file = editor.project?.let { PsiDocumentManager.getInstance(it).getPsiFile(editor.document) }
    val options = file?.let(CodeStyle::getIndentOptions)
    return if (options?.USE_TAB_CHARACTER == true) "\t" else " ".repeat(options?.INDENT_SIZE ?: 4)
}

/**
 * Writes `// text` below the step or method on [line]: below a step, a sibling step with the same
 * indent; below a method, a method wish after it with a blank line before. Returns the offset of
 * the new line's text, or null when [line] shows no step or method.
 */
internal fun writeBelow(editor: Editor, line: Int, text: String): Int? {
    val (region, p) = editor.getUserData(PSEUDO)?.lineAt(line) ?: return null
    val doc = editor.document
    val indent = indentOf(editor, region.startOffset)
    val at = doc.getLineEndOffset(doc.getLineNumber(region.endOffset))
    val insert = (if (p.zoom == 1) "\n\n" else "\n") + indent + "// " + text.trim()
    WriteCommandAction.runWriteCommandAction(editor.project) { doc.insertString(at, insert) }
    editor.putUserData(WRITING, true)
    return at + insert.length - text.trim().length
}

/** The `//` line a step or a method wish starts with: its document line and the text after `//`, or null when it is code. */
private fun ownLine(editor: Editor, region: FoldRegion): Pair<Int, String>? {
    val line = editor.document.getLineNumber(region.startOffset)
    return lineText(editor, line).toString().trimStart().takeIf { it.startsWith("//") }?.let { line to it.removePrefix("//") }
}

/**
 * Tab (+1) and Shift-Tab (-1) on a line you wrote. Returns false when the caret is not on one, so the
 * key does its normal job; true when the key is ours, which changes the text unless there is nowhere to go.
 */
internal fun shiftLine(editor: Editor, line: Int, by: Int): Boolean {
    val pseudo = editor.getUserData(PSEUDO) ?: return false
    val (region, p) = pseudo.lineAt(line) ?: return false
    val (own, rest) = ownLine(editor, region) ?: return false
    val doc = editor.document
    val text = rest.trim()
    val depth = ((rest.length - rest.trimStart().length - 1).coerceAtLeast(0) / 2).coerceAtMost(3)
    val methods = pseudo.regions.filter { (r, q) -> r.isValid && !q.detail && q.zoom == 1 }.keys
    val ownStart = doc.getLineStartOffset(own)
    val ownEnd = minOf(doc.getLineEndOffset(own) + 1, doc.textLength)
    val edit: (() -> Unit)? = if (p.zoom == 1) {
        // A method wish moves into the method above as its last step; Shift-Tab is the normal key.
        if (by < 0) return false
        methods.filter { it.endOffset < region.startOffset }.maxByOrNull { it.endOffset }?.let { prev -> intoMethod(editor, prev, text, ownStart, ownEnd) }
    } else {
        val method = methods.filter { it.startOffset <= region.startOffset && region.endOffset <= it.endOffset }.minByOrNull { it.endOffset - it.startOffset } ?: return false
        val first = pseudo.regions.none { (r, q) -> r.isValid && !q.detail && q.zoom >= 2 && method.startOffset <= r.startOffset && r.startOffset < region.startOffset }
        when {
            by > 0 && depth == 0 && first -> null
            by > 0 || depth > 0 -> {
                val at = ownStart + indentOf(editor, region.startOffset).length
                ({ doc.replaceString(at, doc.getLineEndOffset(own), "//" + " ".repeat(1 + 2 * (depth + by).coerceIn(0, 3)) + text) })
            }
            else -> {
                val after = doc.getLineEndOffset(doc.getLineNumber(method.endOffset))
                val indent = indentOf(editor, method.startOffset)
                ({ doc.insertString(after, "\n\n$indent// $text"); doc.deleteString(ownStart, ownEnd) })
            }
        }
    }
    if (edit != null) {
        WriteCommandAction.runWriteCommandAction(editor.project) { edit() }
        editor.putUserData(WRITING, true)
    }
    return true
}

/** Takes the `//` line out and writes it as the last step of [method], which lies above it. */
private fun intoMethod(editor: Editor, method: FoldRegion, text: String, ownStart: Int, ownEnd: Int): () -> Unit {
    val doc = editor.document
    val closing = doc.getLineNumber(method.endOffset)
    val methodIndent = indentOf(editor, method.startOffset)
    val body = editor.getUserData(PSEUDO)!!.regions.entries.filter { (r, q) -> r.isValid && !q.detail && q.zoom >= 2 && method.startOffset <= r.startOffset && r.endOffset <= method.endOffset }.minByOrNull { it.key.startOffset }
    val indent = body?.let { indentOf(editor, it.key.startOffset) } ?: (methodIndent + indentUnit(editor))
    val brace = method.endOffset - 1
    val alone = doc.charsSequence.subSequence(doc.getLineStartOffset(closing), brace).isBlank()
    return {
        doc.deleteString(ownStart, ownEnd)
        // A closing brace that shares its line (`void f() {}`) moves to a line of its own.
        if (alone) doc.insertString(doc.getLineStartOffset(closing), "$indent// $text\n")
        else doc.insertString(brace, "\n$indent// $text\n$methodIndent")
    }
}

/** Enter on a step or method line asks for the line to write below it; everywhere else Enter is Enter. */
internal class PseudoEnter(private val original: EditorActionHandler) : EditorActionHandler() {
    override fun isEnabledForCaret(editor: Editor, caret: Caret, ctx: DataContext?) = original.isEnabled(editor, caret, ctx)

    override fun doExecute(editor: Editor, caret: Caret?, ctx: DataContext?) {
        val line = caretLine(editor)
        val target = editor.getUserData(PSEUDO)?.lineAt(line) ?: return original.execute(editor, caret, ctx)
        val what = if (target.second.zoom == 1) "New method below (what it does)" else "New step below"
        val text = Messages.showInputDialog(editor.project, what, "Write", null)?.takeIf { it.isNotBlank() } ?: return
        writeBelow(editor, line, text) ?: return
        FileDocumentManager.getInstance().saveDocument(editor.document)
    }
}

/** Tab and Shift-Tab move a line you wrote a level; everywhere else they indent. */
internal abstract class LevelKey(private val original: EditorActionHandler, private val by: Int) : EditorActionHandler() {
    override fun isEnabledForCaret(editor: Editor, caret: Caret, ctx: DataContext?) = editor.getUserData(PSEUDO) != null || original.isEnabled(editor, caret, ctx)

    override fun doExecute(editor: Editor, caret: Caret?, ctx: DataContext?) {
        val before = editor.document.modificationStamp
        if (!shiftLine(editor, caretLine(editor), by)) return original.execute(editor, caret, ctx)
        if (editor.document.modificationStamp == before) return
        FileDocumentManager.getInstance().saveDocument(editor.document)
        refold(editor.project, editor, 2)
    }
}

internal class LevelDown(o: EditorActionHandler) : LevelKey(o, 1)
internal class LevelUp(o: EditorActionHandler) : LevelKey(o, -1)
