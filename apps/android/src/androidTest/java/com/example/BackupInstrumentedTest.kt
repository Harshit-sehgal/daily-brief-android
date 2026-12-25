package com.example

import android.util.Base64
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.backup.BackupManager
import com.example.data.database.AppDatabase
import com.example.data.model.PlanBoard
import com.example.data.model.PlanItem
import com.example.data.security.SecretStore
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A backup has to come back out whole. Android 7's Keystore dropped part of any large document, so
 * these run at sizes well past the point where that began.
 */
@RunWith(AndroidJUnit4::class)
class BackupInstrumentedTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val database = AppDatabase.getDatabase(context)
  private val store = SecretStore(context)
  private val token = System.nanoTime().toString(16)
  private val boardId = "backup_board_$token"

  @After
  fun cleanUp() {
    val db = database.openHelper.writableDatabase
    db.execSQL("DELETE FROM plan_items WHERE boardId = ?", arrayOf(boardId))
    db.execSQL("DELETE FROM plan_boards WHERE id = ?", arrayOf(boardId))
  }

  @Test
  fun aPlanOfAThousandTasksCanBeReadBackFromItsBackup() = runBlocking {
    database.withTransaction {
      val dao = database.planDao()
      dao.insertBoard(
        PlanBoard(
          id = boardId,
          name = boardId,
          nameKey = boardId,
          rank = Long.MAX_VALUE - 1,
          createdAt = 1,
          updatedAt = 1,
        )
      )
      repeat(1_000) { i ->
        dao.insertItem(
          PlanItem(
            id = "backup_${token}_$i",
            boardId = boardId,
            title = "Task $i",
            notes = "Notes for task $i, \u65E5\u672C\u8A9E",
            rank = (i + 1) * 1_000L,
            createdAt = 1,
            updatedAt = 1,
          )
        )
      }
    }

    val manager = BackupManager(context)
    val preview = manager.previewBackup(manager.exportBackup())

    assertTrue(preview.count("plan_items") >= 1_000)
    assertEquals(rowCount("plan_items"), preview.count("plan_items"))
    assertEquals(rowCount("plan_boards"), preview.count("plan_boards"))
  }

  @Test
  fun documentsOfEverySizeRoundTrip() {
    listOf(0, 1, 32_767, 32_768, 65_537, 300_000, 3_000_000).forEach { size ->
      val document = buildString(size) { repeat(size) { append('a' + it % 26) } }
      val encrypted = store.encryptBackup(document)
      assertTrue("$size characters", document == store.decryptBackup(encrypted))
    }
  }

  @Test
  fun aDamagedBackupIsRefused() {
    val encrypted = store.encryptBackup("a plan ".repeat(1_000))
    val parts = encrypted.split(':')
    // The version, the wrapped key's IV and text, the document's IV and text.
    assertEquals(5, parts.size)
    (1..4).forEach { index ->
      val part = parts[index]
      val flipped = (if (part[2] == 'A') 'B' else 'A').toString()
      val damaged = parts.toMutableList().also { it[index] = part.replaceRange(2, 3, flipped) }
      assertNull("part $index", store.decryptBackup(damaged.joinToString(":")))
    }
    assertNull(store.decryptBackup(encrypted.dropLast(8)))
    assertNull(store.decryptBackup(parts.dropLast(1).joinToString(":")))
    assertNull(store.decryptBackup("v2:"))
    assertNull(store.decryptBackup(""))
  }

  @Test
  fun aBackupFromAnOlderVersionStillOpens() {
    // Any write makes sure that the Keystore key exists.
    val key = "backup_test_$token"
    store.write(key, "x")
    store.delete(key)
    val keystoreKey =
      KeyStore.getInstance("AndroidKeyStore")
        .apply { load(null) }
        .getKey("daily_brief.integration_credentials.v1", null) as SecretKey?
    assertNotNull(keystoreKey)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, keystoreKey)
    cipher.updateAAD("daily-brief.backup.v1".toByteArray())
    val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
    val text = Base64.encodeToString(cipher.doFinal("an old plan".toByteArray()), Base64.NO_WRAP)

    assertEquals("an old plan", store.decryptBackup("$iv:$text"))
  }

  private fun rowCount(table: String): Int =
    database.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table").use { cursor ->
      cursor.moveToFirst()
      cursor.getInt(0)
    }
}
