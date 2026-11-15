package com.transformer.docs

import com.transformer.core.{CatalogView, Field}

import java.nio.file.Path

/** The names README's scala blocks leave to their reader (the files and
  * columns a CSV is read by, the views a catalog holds), for the objects
  * `:readme_scala_src` makes of them. A block is compiled, never run, so
  * none has a value. */
trait ReadmeNames {
  def files: IndexedSeq[Path] = ???
  def fields: Seq[Field] = ???
  def tView: CatalogView = ???
  def uView: CatalogView = ???
}
