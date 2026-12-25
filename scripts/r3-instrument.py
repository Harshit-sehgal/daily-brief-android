#!/usr/bin/env python3
"""Measurement branch only: makes the database count the statements it runs, in whichever source tree is checked out."""
import pathlib
base = pathlib.Path("apps/android/src/main/java/com/example/data/database")
(base / "QueryTape.kt").write_text('''package com.example.data.database

import java.util.concurrent.ConcurrentLinkedQueue

object QueryTape {
  val seen = ConcurrentLinkedQueue<Pair<Long, String>>()

  fun add(sql: String) {
    seen += System.nanoTime() to sql
  }
}
''')
f = base / "AppDatabase.kt"
t = f.read_text()
mark = "              .fallbackToDestructiveMigrationFrom(dropAllTables = true, 1, 2)\n"
assert t.count(mark) == 1
f.write_text(t.replace(mark, mark + "              .setQueryCallback(RoomDatabase.QueryCallback { sql, _ -> QueryTape.add(sql) }, java.util.concurrent.Executor { it.run() })\n"))

# The bench answers for Notion itself, so its client has to be replaceable.
f = pathlib.Path("apps/android/src/main/java/com/example/data/api/NotionClient.kt")
t = f.read_text()
mark = "  private val client =\n"
assert t.count(mark) == 1
f.write_text(t.replace(mark, "  var client: OkHttpClient =\n"))
