package dev.rtlume.lsp

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import java.awt.event.MouseEvent
import javax.swing.JList
import javax.swing.ListSelectionModel
import org.eclipse.lsp4j.Command

/**
 * A parsed `slang.quickPick` lens: `arguments[0]` is `{placeholder, items: [{label, description?, value}], onSelectCommand}`
 * (a Gson JsonObject from lsp4j). Each item's [Item.value] is kept as the original [JsonElement] on purpose: it is sent
 * back to the server as is, because the server only accepts an integer `interactionSource` and a rebuilt value could
 * turn `1` into `1.0`.
 */
internal object RtlumeQuickPick {
    class Item(val label: String, val description: String?, val value: JsonElement) {
        /** The popup list text, also what the platform test chooser matches on. */
        override fun toString(): String = label
    }

    class Pick(val title: String?, val items: List<Item>, val onSelectCommand: String)

    /** Null for any shape that cannot make a menu; only `arguments[0]` counts, invalid items are skipped. */
    fun parse(command: Command): Pick? {
        val first = command.arguments?.firstOrNull() as? JsonObject ?: return null
        val onSelectCommand = nonEmptyString(first.get("onSelectCommand")) ?: return null
        val rawItems = first.get("items") as? JsonArray ?: return null
        val items = rawItems.mapNotNull { parseItem(it) }
        if (items.isEmpty()) return null
        val title = (first.get("placeholder") as? JsonPrimitive)?.takeIf { it.isString }?.asString
        return Pick(title, items, onSelectCommand)
    }

    private fun parseItem(element: JsonElement): Item? {
        val obj = element as? JsonObject ?: return null
        val label = nonEmptyString(obj.get("label")) ?: return null
        val value = obj.get("value")?.takeIf { it !is JsonNull } ?: return null
        val description = (obj.get("description") as? JsonPrimitive)?.takeIf { it.isString }?.asString
        return Item(label, description, value)
    }

    private fun nonEmptyString(element: JsonElement?): String? {
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.asString.takeIf { it.isNotEmpty() }
    }

    /** The label in the normal color with the description after it in gray. */
    fun renderer(): ColoredListCellRenderer<Item> = object : ColoredListCellRenderer<Item>() {
        override fun customizeCellRenderer(list: JList<out Item>, value: Item?, index: Int, selected: Boolean, hasFocus: Boolean) {
            if (value == null) return
            append(value.label)
            value.description?.let { append(" $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
        }
    }

    /**
     * Shows the menu at the click when there is one, else in the selected editor (silently nothing when there is none,
     * like the platform's own LSP navigation popup). Cancelling does nothing; [onChosen] runs for a picked item.
     */
    fun show(project: Project, pick: Pick, mouseEvent: MouseEvent?, onChosen: (Item) -> Unit) {
        val display: (JBPopup) -> Unit = if (mouseEvent != null) {
            { it.show(RelativePoint(mouseEvent)) }
        } else {
            val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return
            { it.showInBestPositionFor(editor) }
        }
        val builder = JBPopupFactory.getInstance()
            .createPopupChooserBuilder(pick.items)
            .setRenderer(renderer())
            .setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
            .setItemChosenCallback { onChosen(it) }
        pick.title?.let { builder.setTitle(it) }
        display(builder.createPopup())
    }
}
