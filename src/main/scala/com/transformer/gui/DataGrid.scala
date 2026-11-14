package com.transformer.gui

import atlantafx.base.theme.Styles
import com.transformer.core.{DataType, Schema}

import javafx.beans.property.ReadOnlyObjectWrapper
import javafx.collections.FXCollections
import javafx.scene.control.{ContextMenu, Label, MenuItem, SelectionMode, TableCell, TableColumn, TableView}
import javafx.scene.input.{Clipboard, ClipboardContent, KeyCode, KeyCodeCombination, KeyCombination, KeyEvent}
import javafx.scene.layout.VBox

import scala.jdk.CollectionConverters._

/** Rows in a table: a column per field, headed by its name and type. A cell
  * shows its value as [[RowSample.format]] writes it, NULL in its own style,
  * a number to the right; sorting a column orders the values, not their
  * text. ⌘C (Ctrl+C) copies the selected rows as tab-separated text with
  * the header. The SQL console, a task's output and the data viewer's samples
  * all show rows in one. What a cell says, how wide a column is, how values
  * sort and what a copy holds are [[RowSample]]'s; the grid lays them out. */
final class DataGrid extends TableView[Array[Any]] {

  getStyleClass.addAll("data-table", Styles.STRIPED, Styles.DENSE)
  getSelectionModel.setSelectionMode(SelectionMode.MULTIPLE)
  private var fieldNames: IndexedSeq[String] = IndexedSeq.empty

  private val copyCombo = new KeyCodeCombination(KeyCode.C, KeyCombination.SHORTCUT_DOWN)
  addEventHandler(KeyEvent.KEY_PRESSED, (e: KeyEvent) => if (copyCombo.`match`(e)) { copySelection(); e.consume() })
  private val copyItem = new MenuItem("Copy rows")
  copyItem.setOnAction(_ => copySelection())
  setContextMenu(new ContextMenu(copyItem))

  /** Show `rows`, each an array of `schema`'s values in order, each column
    * as wide as its header and the first rows' values, within limits. */
  def show(schema: Schema, rows: Seq[Array[Any]]): Unit = {
    getColumns.clear()
    fieldNames = schema.fieldNames
    schema.fields.iterator.zipWithIndex.foreach { case (field, i) =>
      val col = column(field.name, field.dataType, i)
      col.setPrefWidth(RowSample.columnWidth(field.name, field.dataType, rows, i))
      getColumns.add(col)
    }
    setItems(FXCollections.observableArrayList(rows: _*))
  }

  def clear(): Unit = {
    getColumns.clear()
    getItems.clear()
    fieldNames = IndexedSeq.empty
  }

  def setPlaceholderText(text: String): Unit = {
    val l = new Label(text)
    l.getStyleClass.add("hint")
    l.setWrapText(true)
    setPlaceholder(l)
  }

  private def column(name: String, dataType: DataType, index: Int): TableColumn[Array[Any], Any] = {
    val col = new TableColumn[Array[Any], Any]()
    val title = new Label(name)
    title.getStyleClass.add("column-name")
    val typeLabel = new Label(DataType.sqlName(dataType))
    typeLabel.getStyleClass.add("column-type")
    col.setGraphic(new VBox(0, title, typeLabel))
    col.setCellValueFactory(features => {
      val row = features.getValue
      new ReadOnlyObjectWrapper[Any](if (row != null && index < row.length) row(index) else null)
    })
    val numeric = DataType.isNumeric(dataType)
    col.setCellFactory(_ => new TableCell[Array[Any], Any] {
      override def updateItem(item: Any, empty: Boolean): Unit = {
        super.updateItem(item, empty)
        getStyleClass.removeAll("null-cell", "number-cell")
        if (empty) setText(null)
        else if (item == null) {
          setText("NULL")
          getStyleClass.add("null-cell")
        } else {
          setText(RowSample.format(item))
          if (numeric) getStyleClass.add("number-cell")
        }
      }
    })
    col.setComparator(RowSample.ValueOrdering)
    col
  }

  private def copySelection(): Unit = {
    val rows = getSelectionModel.getSelectedItems
    if (rows.isEmpty) return
    val content = new ClipboardContent()
    content.putString(RowSample.tabSeparated(fieldNames, rows.asScala))
    Clipboard.getSystemClipboard.setContent(content)
    ()
  }
}
