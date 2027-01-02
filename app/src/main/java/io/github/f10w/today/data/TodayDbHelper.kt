package io.github.f10w.today.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class TodayDbHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.rawQuery("PRAGMA synchronous = NORMAL", null).close()
        db.rawQuery("PRAGMA temp_store = MEMORY", null).close()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE app_sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                package_name TEXT NOT NULL,
                start_ms INTEGER NOT NULL,
                end_ms INTEGER NOT NULL,
                day_key INTEGER NOT NULL,
                source INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE UNIQUE INDEX idx_sessions_dedup ON app_sessions(package_name, start_ms)")
        db.execSQL("CREATE INDEX idx_sessions_day ON app_sessions(day_key, start_ms)")

        db.execSQL(
            """
            CREATE TABLE daily_app_stats (
                day_key INTEGER NOT NULL,
                package_name TEXT NOT NULL,
                foreground_ms INTEGER NOT NULL DEFAULT 0,
                launch_count INTEGER NOT NULL DEFAULT 0,
                rx_bytes INTEGER NOT NULL DEFAULT 0,
                tx_bytes INTEGER NOT NULL DEFAULT 0,
                wakeup_count INTEGER NOT NULL DEFAULT 0,
                est_power_mah REAL NOT NULL DEFAULT 0,
                PRIMARY KEY (day_key, package_name)
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE daily_device_summary (
                day_key INTEGER PRIMARY KEY,
                screen_on_ms INTEGER NOT NULL DEFAULT 0,
                unlock_count INTEGER NOT NULL DEFAULT 0,
                total_charged_pct INTEGER NOT NULL DEFAULT 0,
                total_drained_pct INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE battery_cycles (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                cycle_type INTEGER NOT NULL,
                start_ms INTEGER NOT NULL,
                end_ms INTEGER,
                start_level INTEGER NOT NULL,
                end_level INTEGER,
                screen_on_ms INTEGER NOT NULL DEFAULT 0,
                avg_power_mw INTEGER,
                peak_temp_dc INTEGER
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_cycles_start ON battery_cycles(start_ms DESC)")

        db.execSQL(
            """
            CREATE TABLE battery_samples (
                ts_ms INTEGER PRIMARY KEY,
                day_key INTEGER NOT NULL,
                cycle_id INTEGER,
                level INTEGER NOT NULL,
                status INTEGER NOT NULL,
                screen_on INTEGER NOT NULL,
                current_ua INTEGER,
                voltage_mv INTEGER,
                temp_dc INTEGER,
                source INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_battery_day ON battery_samples(day_key, ts_ms)")
        db.execSQL("CREATE INDEX idx_battery_cycle ON battery_samples(cycle_id, ts_ms)")

        db.execSQL(
            """
            CREATE TABLE todos (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                target_day INTEGER NOT NULL,
                origin_day INTEGER NOT NULL,
                is_done INTEGER NOT NULL DEFAULT 0,
                sort_order INTEGER NOT NULL DEFAULT 0,
                created_ms INTEGER NOT NULL,
                completed_ms INTEGER,
                rollover_enabled INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_todos_day ON todos(target_day, is_done, sort_order)")
        db.execSQL("CREATE INDEX idx_todos_origin ON todos(origin_day)")

        db.execSQL(
            """
            CREATE TABLE meta_kv (
                k TEXT PRIMARY KEY,
                v TEXT NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_labels (
                package_name TEXT PRIMARY KEY,
                label TEXT NOT NULL
            )
            """.trimIndent()
        )

        createBatteryEtaTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS app_labels (
                    package_name TEXT PRIMARY KEY,
                    label TEXT NOT NULL
                )
                """.trimIndent()
            )
        }
        if (oldVersion < 3) {
            createBatteryEtaTables(db)
        }
    }

    private fun createBatteryEtaTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS battery_rate_buckets (
                mode INTEGER NOT NULL,
                bucket INTEGER NOT NULL,
                sec_per_pct REAL NOT NULL,
                avg_power_mw REAL NOT NULL DEFAULT 0,
                weight REAL NOT NULL DEFAULT 0,
                updated_ms INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (mode, bucket)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS battery_eta_snapshots (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts_ms INTEGER NOT NULL,
                mode INTEGER NOT NULL,
                start_level INTEGER NOT NULL,
                target_level INTEGER NOT NULL,
                predicted_ms INTEGER NOT NULL,
                power_mw INTEGER,
                resolved INTEGER NOT NULL DEFAULT 0,
                actual_ms INTEGER,
                error_ratio REAL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_eta_snap_open ON battery_eta_snapshots(resolved, ts_ms)")
    }

    companion object {
        const val DB_NAME = "today.db"
        const val DB_VERSION = 3
    }
}
