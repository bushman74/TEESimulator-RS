/*
 * Copyright 2026 TEESimulator contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.matrix.TEESimulator.util

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import org.matrix.TEESimulator.logging.SystemLogger

/**
 * GMS stores the Play Protect certification verdict in `gservices.db` as:
 *
 *   uncertified_status = 1
 *   uncertified_status_expiration_time_ms = <epoch millis>
 *   uncertified_status_expiration_remaining_time_ms = <millis>
 *
 * The row survives keybox, fingerprint and target-list changes until it expires. Play Store then
 * keeps showing "Device is not certified" even when the new configuration would be accepted on a
 * fresh checkin. Removing the row forces GMS to ask again on its next checkin.
 *
 * The daemon already runs as root. This is intentionally not a timer: it runs when the attestation
 * inputs change and once at startup, and only when the row is actually present. GMS and Play Store
 * are force-stopped first so SQLite cannot flush the old row back over the edit. No reboot is
 * involved; Android restarts GMS on demand.
 */
object GmsUncertifiedCache {
    private const val GMS_PACKAGE = "com.google.android.gms"
    private const val VENDING_PACKAGE = "com.android.vending"
    private const val DB_PATH = "/data/data/com.google.android.gms/databases/gservices.db"
    private const val MIN_INTERVAL_MS = 30_000L
    private val lastClearAt = AtomicLong(0L)
    private val lock = Any()

    /** Runs the cleanup off the caller's thread; safe to call from the config FileObserver. */
    fun clearAsync(reason: String) {
        Thread({ clear(reason) }, "gms-uncertified-cache").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Returns true when at least one `uncertified_status%` row was deleted. False means there was
     * nothing to do, the database was absent, or the process lacked access.
     */
    fun clear(reason: String): Boolean = synchronized(lock) {
        val now = System.currentTimeMillis()
        if (now - lastClearAt.get() < MIN_INTERVAL_MS) return false
        val dbFile = File(DB_PATH)
        if (!dbFile.isFile) return false

        if (!hasUncertifiedRow()) return false

        SystemLogger.info("Clearing GMS uncertified-status cache ($reason)")
        forceStop(GMS_PACKAGE)
        forceStop(VENDING_PACKAGE)
        // Give the framework a moment to tear down the database handles before opening it.
        runCatching { Thread.sleep(300L) }

        val deleted =
            runCatching {
                    SQLiteDatabase.openDatabase(
                            DB_PATH,
                            null,
                            SQLiteDatabase.OPEN_READWRITE,
                        )
                        .use { db ->
                            val count =
                                db.delete(
                                    "main",
                                    "name LIKE ?",
                                    arrayOf("uncertified_status%"),
                                )
                            runCatching { db.execSQL("PRAGMA wal_checkpoint(TRUNCATE)") }
                            count
                        }
                }
                .onFailure { SystemLogger.error("Failed to clear GMS uncertified cache", it) }
                .getOrDefault(0)

        if (deleted > 0) {
            lastClearAt.set(now)
            SystemLogger.info("Cleared $deleted GMS uncertified-status row(s); next checkin will re-evaluate")
            true
        } else {
            false
        }
    }

    private fun hasUncertifiedRow(): Boolean =
        runCatching {
                SQLiteDatabase.openDatabase(DB_PATH, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery(
                            "SELECT 1 FROM main WHERE name LIKE 'uncertified_status%' LIMIT 1",
                            null,
                        )
                        .use { it.moveToFirst() }
                }
            }
            .onFailure { SystemLogger.warning("Could not read GMS gservices.db: ${it.message}") }
            .getOrDefault(false)

    private fun forceStop(packageName: String) {
        runCatching {
                val process = ProcessBuilder("am", "force-stop", packageName).start()
                process.waitFor()
                SystemLogger.debug("force-stopped $packageName for uncertified-cache clear")
            }
            .onFailure { SystemLogger.warning("Could not force-stop $packageName: ${it.message}") }
    }
}
