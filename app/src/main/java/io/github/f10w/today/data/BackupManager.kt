package io.github.f10w.today.data

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

class BackupManager(
    private val context: Context,
    private val dbHelper: TodayDbHelper
) {
    fun exportSqlite(uri: Uri): Boolean {
        val db = dbHelper.writableDatabase
        // Flush WAL frames into the main DB file for a consistent single-file snapshot.
        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).close()
        val dbFile = context.getDatabasePath(TodayDbHelper.DB_NAME)
        if (!dbFile.exists()) return false
        context.contentResolver.openOutputStream(uri)?.use { out ->
            FileInputStream(dbFile).use { input ->
                input.copyTo(out)
            }
            return true
        }
        return false
    }

    fun importSqlite(uri: Uri): Boolean {
        val temp = File(context.cacheDir, "restore_candidate.db")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(temp).use { out -> input.copyTo(out) }
        } ?: return false

        // Validate SQLite magic header ("SQLite format 3\0")
        if (temp.length() < 100) {
            temp.delete()
            return false
        }
        val header = ByteArray(16)
        FileInputStream(temp).use { it.read(header) }
        if (!header.decodeToString().startsWith("SQLite format 3")) {
            temp.delete()
            return false
        }

        dbHelper.close()
        val target = context.getDatabasePath(TodayDbHelper.DB_NAME)
        File("${target.path}-wal").delete()
        File("${target.path}-shm").delete()
        temp.copyTo(target, overwrite = true)
        temp.delete()
        // Re-open to verify integrity
        dbHelper.readableDatabase.rawQuery("PRAGMA quick_check", null).use { c ->
            return c.moveToFirst() && c.getString(0).equals("ok", ignoreCase = true)
        }
    }

    fun exportJson(uri: Uri): Boolean {
        val db = dbHelper.readableDatabase
        val root = JSONObject()
        root.put("schema_version", TodayDbHelper.DB_VERSION)
        root.put("exported_ms", System.currentTimeMillis())

        val summaries = JSONArray()
        db.rawQuery("SELECT day_key, screen_on_ms, unlock_count, total_charged_pct, total_drained_pct FROM daily_device_summary ORDER BY day_key DESC", null).use { c ->
            while (c.moveToNext()) {
                summaries.put(
                    JSONObject()
                        .put("day_key", c.getInt(0))
                        .put("screen_on_ms", c.getLong(1))
                        .put("unlock_count", c.getInt(2))
                        .put("total_charged_pct", c.getInt(3))
                        .put("total_drained_pct", c.getInt(4))
                )
            }
        }
        root.put("daily_device_summary", summaries)

        val apps = JSONArray()
        db.rawQuery("SELECT day_key, package_name, foreground_ms, launch_count, rx_bytes, tx_bytes, wakeup_count, est_power_mah FROM daily_app_stats ORDER BY day_key DESC, foreground_ms DESC", null).use { c ->
            while (c.moveToNext()) {
                apps.put(
                    JSONObject()
                        .put("day_key", c.getInt(0))
                        .put("package_name", c.getString(1))
                        .put("foreground_ms", c.getLong(2))
                        .put("launch_count", c.getInt(3))
                        .put("rx_bytes", c.getLong(4))
                        .put("tx_bytes", c.getLong(5))
                        .put("wakeup_count", c.getInt(6))
                        .put("est_power_mah", c.getDouble(7))
                )
            }
        }
        root.put("daily_app_stats", apps)

        val cycles = JSONArray()
        db.rawQuery("SELECT id, cycle_type, start_ms, end_ms, start_level, end_level, screen_on_ms, avg_power_mw, peak_temp_dc FROM battery_cycles ORDER BY start_ms DESC", null).use { c ->
            while (c.moveToNext()) {
                cycles.put(
                    JSONObject()
                        .put("id", c.getLong(0))
                        .put("cycle_type", c.getInt(1))
                        .put("start_ms", c.getLong(2))
                        .put("end_ms", if (c.isNull(3)) JSONObject.NULL else c.getLong(3))
                        .put("start_level", c.getInt(4))
                        .put("end_level", if (c.isNull(5)) JSONObject.NULL else c.getInt(5))
                        .put("screen_on_ms", c.getLong(6))
                        .put("avg_power_mw", if (c.isNull(7)) JSONObject.NULL else c.getInt(7))
                        .put("peak_temp_dc", if (c.isNull(8)) JSONObject.NULL else c.getInt(8))
                )
            }
        }
        root.put("battery_cycles", cycles)

        val todos = JSONArray()
        db.rawQuery("SELECT id, title, target_day, origin_day, is_done, created_ms, completed_ms FROM todos ORDER BY target_day DESC, sort_order ASC", null).use { c ->
            while (c.moveToNext()) {
                todos.put(
                    JSONObject()
                        .put("id", c.getLong(0))
                        .put("title", c.getString(1))
                        .put("target_day", c.getInt(2))
                        .put("origin_day", c.getInt(3))
                        .put("is_done", c.getInt(4) == 1)
                        .put("created_ms", c.getLong(5))
                        .put("completed_ms", if (c.isNull(6)) JSONObject.NULL else c.getLong(6))
                )
            }
        }
        root.put("todos", todos)

        val etaBuckets = JSONArray()
        db.rawQuery("SELECT mode, bucket, sec_per_pct, avg_power_mw, weight, updated_ms FROM battery_rate_buckets ORDER BY mode ASC, bucket ASC", null).use { c ->
            while (c.moveToNext()) {
                etaBuckets.put(
                    JSONObject()
                        .put("mode", c.getInt(0))
                        .put("bucket", c.getInt(1))
                        .put("sec_per_pct", c.getDouble(2))
                        .put("avg_power_mw", c.getDouble(3))
                        .put("weight", c.getDouble(4))
                        .put("updated_ms", c.getLong(5))
                )
            }
        }
        root.put("battery_rate_buckets", etaBuckets)

        context.contentResolver.openOutputStream(uri)?.use { out ->
            out.write(root.toString(2).toByteArray(Charsets.UTF_8))
            return true
        }
        return false
    }

    fun exportCsv(uri: Uri): Boolean {
        val db = dbHelper.readableDatabase
        val sb = StringBuilder()
        sb.append('\uFEFF') // UTF-8 BOM for Excel compatibility
        sb.appendLine("type,day_key,key_or_title,value1,value2,value3,value4")

        db.rawQuery("SELECT day_key, package_name, foreground_ms, launch_count, rx_bytes + tx_bytes, est_power_mah FROM daily_app_stats ORDER BY day_key DESC, foreground_ms DESC", null).use { c ->
            while (c.moveToNext()) {
                sb.append("app_stat,")
                    .append(c.getInt(0)).append(',')
                    .append(csvEscape(c.getString(1))).append(',')
                    .append(c.getLong(2)).append(',')
                    .append(c.getInt(3)).append(',')
                    .append(c.getLong(4)).append(',')
                    .append(c.getDouble(5)).append('\n')
            }
        }
        db.rawQuery("SELECT target_day, title, is_done, origin_day, COALESCE(completed_ms, 0) FROM todos ORDER BY target_day DESC, sort_order ASC", null).use { c ->
            while (c.moveToNext()) {
                sb.append("todo,")
                    .append(c.getInt(0)).append(',')
                    .append(csvEscape(c.getString(1))).append(',')
                    .append(c.getInt(2)).append(',')
                    .append(c.getInt(3)).append(',')
                    .append(c.getLong(4)).append(",\n")
            }
        }
        db.rawQuery("SELECT day_key, ts_ms, level, status, COALESCE(current_ua, 0), COALESCE(voltage_mv, 0) FROM battery_samples ORDER BY ts_ms DESC LIMIT 20000", null).use { c ->
            while (c.moveToNext()) {
                sb.append("battery,")
                    .append(c.getInt(0)).append(',')
                    .append(c.getLong(1)).append(',')
                    .append(c.getInt(2)).append(',')
                    .append(c.getInt(3)).append(',')
                    .append(c.getInt(4)).append(',')
                    .append(c.getInt(5)).append('\n')
            }
        }

        context.contentResolver.openOutputStream(uri)?.use { out ->
            out.write(sb.toString().toByteArray(Charsets.UTF_8))
            return true
        }
        return false
    }

    private fun csvEscape(s: String): String {
        val needsQuotes = s.contains(',') || s.contains('"') || s.contains('\n')
        return if (needsQuotes) "\"${s.replace("\"", "\"\"")}\"" else s
    }
}
