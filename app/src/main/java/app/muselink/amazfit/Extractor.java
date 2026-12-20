package app.muselink.amazfit;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Reads only the small activity summary Muse needs from Zepp's databases.
 * The databases are always opened read-only. This class is used both by the
 * root helper process (direct read) and by the app process (copied files).
 */
public final class Extractor {
    private static final int SLEEP_SUMMARY = 11000;
    private static final int STEPS_DAILY = 18001;
    private static final int HEART_RATE_MIN = 12001;
    private static final int CALORIES_DAILY = 18002;
    private static final int EXERCISE_MIN_DAILY = 18003;
    private static final int HRV_DAILY = 5004;

    private Extractor() {
    }

    public static JSONObject extract(File dbDir, int days) throws Exception {
        File healthMatrix = findHealthMatrix(dbDir);
        if (healthMatrix == null) {
            throw new IllegalStateException("HealthMatrix_*.db not found in " + dbDir);
        }

        JSONObject result = new JSONObject();
        result.put("extracted_at_jst", formatJst(System.currentTimeMillis()));
        result.put("note", "sampleType meanings checked against the Zepp app screen");

        SQLiteDatabase db = openReadOnly(healthMatrix);
        try {
            result.put("sleep_summary", sleepSummaries(db, days));
            result.put("steps_daily", dailyQuantity(db, STEPS_DAILY, days));
            result.put("calories_daily", dailyQuantity(db, CALORIES_DAILY, days));
            result.put("exercise_min_daily", dailyQuantity(db, EXERCISE_MIN_DAILY, days));
            result.put("hrv_daily", dailyQuantity(db, HRV_DAILY, days));
            // Per-minute steps (21001, recent Zepp versions) are the best
            // "moving right now?" signal; SpO2 (4002), respiratory rate
            // (11002) and charge (17001) help judge sleep/recovery.
            long nowMs = System.currentTimeMillis();
            JSONObject activity = new JSONObject();
            activity.put("steps_last_10min",
                    number(sumQuantitySince(db, 21001, nowMs - 10L * 60 * 1000)));
            activity.put("steps_last_60min",
                    number(sumQuantitySince(db, 21001, nowMs - 60L * 60 * 1000)));
            activity.put("steps_latest_minute", latestQuantity(db, 21001));
            activity.put("spo2_latest", latestQuantity(db, 4002));
            activity.put("respiratory_latest", latestQuantity(db, 11002));
            activity.put("charge_latest", latestCharge(db));
            result.put("activity", activity);
            // Body score from the body-composition scale (1012); its record
            // time matches the app screen. Measured only when the user steps
            // on the scale, so check at_jst.
            result.put("body_score_latest", latestQuantity(db, 1012));

            JSONObject heartRate = heartRateFromBlob(db);
            if (heartRate == null) heartRate = heartRateRecent(db);
            result.put("heart_rate", heartRate == null ? JSONObject.NULL : heartRate);
            if (heartRate != null) {
                result.put("latest_heart_rate_at_jst", heartRate.optString("latest_jst"));
            }
        } finally {
            db.close();
        }

        File origin = findOriginDb(dbDir);
        if (origin != null) {
            result.put("distance_daily", distanceDaily(origin, days));
        }
        File restHeart = new File(dbDir, "RestHeartDb");
        if (restHeart.isFile()) {
            result.put("resting_hr_daily", restingHrDaily(restHeart, days));
        }
        return result;
    }

    public static File findHealthMatrix(File dbDir) {
        File[] files = dbDir.listFiles();
        if (files == null) return null;
        File best = null;
        for (File f : files) {
            String n = f.getName();
            if (n.startsWith("HealthMatrix_") && n.endsWith(".db")) {
                if (best == null || f.length() > best.length()) best = f;
            }
        }
        return best;
    }

    /**
     * Picks the most recently modified origin_db_*. Files of watches used
     * earlier keep their own device ID and can stay in the directory, and
     * listFiles() returns them in no defined order.
     */
    public static File findOriginDb(File dbDir) {
        File[] files = dbDir.listFiles();
        if (files == null) return null;
        File best = null;
        for (File f : files) {
            String n = f.getName();
            if (n.startsWith("origin_db_")
                    && !n.endsWith("-journal")
                    && !n.endsWith("-wal")
                    && !n.endsWith("-shm")) {
                if (best == null || f.lastModified() > best.lastModified()) best = f;
            }
        }
        return best;
    }

    private static SQLiteDatabase openReadOnly(File file) {
        return SQLiteDatabase.openDatabase(
                file.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
    }

    /**
     * Orders rows that share a startDate so that the best one comes first:
     * rows not flagged tobeDelete, then the most recently updated. Rows
     * flagged tobeDelete are not dropped outright (its meaning is not
     * confirmed against the app); they only lose to a live row for the
     * same moment. Duplicates can come from several dataSourceIds (devices).
     */
    private static final String BEST_FIRST =
            "COALESCE(s.tobeDelete, 0), s.updateDate DESC, s.dataId DESC";

    private static JSONArray dailyQuantity(SQLiteDatabase db, int sampleType, int days)
            throws Exception {
        List<JSONObject> rows = new ArrayList<>();
        String today = formatJstDate(System.currentTimeMillis());
        try (Cursor c = db.rawQuery(
                "SELECT s.startDate, q.quantity "
                        + "FROM Samples s JOIN QuantitySamples q USING(dataId) "
                        + "WHERE s.sampleType = ? "
                        + "ORDER BY s.startDate DESC, " + BEST_FIRST + " LIMIT ?",
                new String[]{String.valueOf(sampleType), String.valueOf(days * 4)})) {
            long previousStart = Long.MIN_VALUE;
            while (c.moveToNext() && rows.size() < days) {
                long start = c.getLong(0);
                if (start == previousStart) continue; // keep the best row only
                previousStart = start;
                JSONObject row = new JSONObject();
                row.put("start_jst", formatJst(start));
                // Daily rows start at 09:00 JST (00:00 UTC) of their day.
                String date = formatJstDate(start);
                row.put("date", date);
                // Today's value is still growing; do not read it as final.
                row.put("is_partial", date.equals(today));
                putNumber(row, "value", c, 1);
                rows.add(row);
            }
        }
        Collections.reverse(rows);
        JSONArray out = new JSONArray();
        for (JSONObject row : rows) out.put(row);
        return out;
    }

    private static JSONArray sleepSummaries(SQLiteDatabase db, int days) throws Exception {
        String[] keys = {"dateString", "score", "deepTime", "lightTime", "remTime",
                "wakeTime", "wakeCount", "fallSleepTime", "mainStart", "mainEnd"};
        StringBuilder cols = new StringBuilder();
        for (int i = 0; i < keys.length; i++) {
            if (i > 0) cols.append(", ");
            String value = keys[i].equals("dateString")
                    ? "v.stringValue" : "v.numericalValue";
            cols.append("MAX(CASE WHEN k.key='").append(keys[i])
                    .append("' THEN ").append(value).append(" END) AS ")
                    .append(keys[i]);
        }
        String sql = "SELECT s.startDate, s.endDate, " + cols
                + " FROM Samples s "
                + "JOIN ExtraDataValues v ON v.objectId = s.dataId "
                + "JOIN ExtraDataKeys k ON k.keyId = v.keyId "
                + "WHERE s.sampleType = ? "
                + "GROUP BY s.dataId ORDER BY s.startDate DESC, " + BEST_FIRST
                + " LIMIT ?";
        List<JSONObject> rows = new ArrayList<>();
        try (Cursor c = db.rawQuery(sql,
                new String[]{String.valueOf(SLEEP_SUMMARY), String.valueOf(days * 4)})) {
            long previousStart = Long.MIN_VALUE;
            while (c.moveToNext() && rows.size() < days) {
                long start = c.getLong(0);
                if (start == previousStart) continue; // keep the best row only
                previousStart = start;
                JSONObject row = new JSONObject();
                row.put("start_jst", formatJst(start));
                row.put("end_jst", formatJst(c.getLong(1)));
                for (int i = 0; i < keys.length; i++) {
                    int col = i + 2;
                    if (c.isNull(col)) {
                        row.put(keys[i], JSONObject.NULL);
                    } else if (keys[i].equals("dateString")) {
                        row.put(keys[i], c.getString(col));
                    } else {
                        putNumber(row, keys[i], c, col);
                    }
                }
                rows.add(row);
            }
        }
        Collections.reverse(rows);
        JSONArray out = new JSONArray();
        for (JSONObject row : rows) out.put(row);
        return out;
    }

    /**
     * Fresh HR lives in the 7001 daily binary (1440 min x 8 bytes):
     * byte 3 is bpm (255 = no data, 254 = future minute), checked against
     * the heart-rate graph in the Zepp app.
     * The 12001 per-minute samples lag by hours.
     */
    private static JSONObject heartRateFromBlob(SQLiteDatabase db)
            throws Exception {
        // Several rows can share the newest day (several dataSourceIds, or
        // a row flagged tobeDelete). Try them best-first and use the first
        // one that holds a reading; older days are left to heartRateRecent.
        try (Cursor c = db.rawQuery(
                "SELECT s.startDate, b.payload FROM Samples s "
                        + "JOIN BinarySamples b USING(dataId) "
                        + "WHERE s.sampleType = 7001 AND s.startDate = "
                        + "(SELECT MAX(startDate) FROM Samples WHERE sampleType = 7001) "
                        + "ORDER BY " + BEST_FIRST + " LIMIT 8", null)) {
            while (c.moveToNext()) {
                if (c.isNull(1)) continue;
                JSONObject out = heartRateFromDayBlob(c.getLong(0), c.getBlob(1));
                if (out != null) return out;
            }
        }
        return null;
    }

    private static JSONObject heartRateFromDayBlob(long dayStartMs, byte[] blob)
            throws Exception {
        if (blob == null || blob.length < 8) return null;
        long nowMs = System.currentTimeMillis();
        int latestMinute = -1;
        int latestBpm = 0;
        int count = 0;
        int min = Integer.MAX_VALUE;
        int max = 0;
        long sum = 0;
        int minutes = Math.min(1440, blob.length / 8);
        for (int m = 0; m < minutes; m++) {
            int bpm = blob[m * 8 + 3] & 0xFF;
            long atMs = dayStartMs + m * 60000L;
            if (bpm < 30 || bpm > 200 || atMs > nowMs) continue;
            latestMinute = m;
            latestBpm = bpm;
            if (atMs > nowMs - 3600000L) {
                count++;
                sum += bpm;
                if (bpm < min) min = bpm;
                if (bpm > max) max = bpm;
            }
        }
        if (latestMinute < 0) return null;
        JSONObject out = new JSONObject();
        out.put("latest_jst", formatJst(dayStartMs + latestMinute * 60000L));
        out.put("latest_bpm", latestBpm);
        out.put("source", "7001-blob");
        if (count > 0) {
            JSONObject hour = new JSONObject();
            hour.put("samples", count);
            hour.put("min", min);
            hour.put("max", max);
            hour.put("avg", Math.round(sum * 10.0 / count) / 10.0);
            out.put("last_hour", hour);
        }
        return out;
    }

    private static JSONObject heartRateRecent(SQLiteDatabase db) throws Exception {
        long latestMs;
        double latestBpm;
        try (Cursor c = db.rawQuery(
                "SELECT s.startDate, q.quantity "
                        + "FROM Samples s JOIN QuantitySamples q USING(dataId) "
                        + "WHERE s.sampleType = ? ORDER BY s.startDate DESC LIMIT 1",
                new String[]{String.valueOf(HEART_RATE_MIN)})) {
            if (!c.moveToFirst()) return null;
            latestMs = c.getLong(0);
            latestBpm = c.getDouble(1);
        }
        JSONObject out = new JSONObject();
        out.put("latest_jst", formatJst(latestMs));
        out.put("latest_bpm", number(latestBpm));
        try (Cursor c = db.rawQuery(
                "SELECT COUNT(*), MIN(q.quantity), MAX(q.quantity), AVG(q.quantity) "
                        + "FROM Samples s JOIN QuantitySamples q USING(dataId) "
                        + "WHERE s.sampleType = ? AND s.startDate > ? - 3600000",
                new String[]{String.valueOf(HEART_RATE_MIN), String.valueOf(latestMs)})) {
            if (c.moveToFirst()) {
                JSONObject hour = new JSONObject();
                hour.put("samples", c.getLong(0));
                if (!c.isNull(1)) hour.put("min", number(c.getDouble(1)));
                if (!c.isNull(2)) hour.put("max", number(c.getDouble(2)));
                if (!c.isNull(3)) {
                    hour.put("avg", Math.round(c.getDouble(3) * 10.0) / 10.0);
                }
                out.put("last_hour", hour);
            }
        }
        return out;
    }

    private static JSONArray distanceDaily(File originDb, int days) throws Exception {
        List<JSONObject> rows = new ArrayList<>();
        SQLiteDatabase db = openReadOnly(originDb);
        try (Cursor c = db.rawQuery(
                "SELECT DATE, SUMMARY FROM DATE_DATA WHERE TYPE=0 "
                        + "ORDER BY DATE DESC LIMIT ?",
                new String[]{String.valueOf(days)})) {
            while (c.moveToNext()) {
                JSONObject row = new JSONObject();
                row.put("date", c.isNull(0) ? JSONObject.NULL : c.getString(0));
                JSONObject stp = new JSONObject();
                try {
                    JSONObject summary = new JSONObject(c.getString(1));
                    stp = summary.optJSONObject("stp");
                    if (stp == null) stp = new JSONObject();
                } catch (Exception ignored) {
                    // Keep the row with null values if SUMMARY is not JSON.
                }
                row.put("distance_m", stp.has("dis") ? stp.get("dis") : JSONObject.NULL);
                row.put("steps", stp.has("ttl") ? stp.get("ttl") : JSONObject.NULL);
                row.put("kcal", stp.has("cal") ? stp.get("cal") : JSONObject.NULL);
                rows.add(row);
            }
        } finally {
            db.close();
        }
        Collections.reverse(rows);
        JSONArray out = new JSONArray();
        for (JSONObject row : rows) out.put(row);
        return out;
    }

    private static JSONArray restingHrDaily(File restHeartDb, int days) throws Exception {
        List<JSONObject> rows = new ArrayList<>();
        SQLiteDatabase db = openReadOnly(restHeartDb);
        try (Cursor c = db.rawQuery(
                "SELECT date, heartRate FROM rest_heart_rate "
                        + "ORDER BY timestamp DESC LIMIT ?",
                new String[]{String.valueOf(days)})) {
            while (c.moveToNext()) {
                JSONObject row = new JSONObject();
                row.put("date", c.isNull(0) ? JSONObject.NULL : c.getString(0));
                putNumber(row, "bpm", c, 1);
                rows.add(row);
            }
        } finally {
            db.close();
        }
        Collections.reverse(rows);
        JSONArray out = new JSONArray();
        for (JSONObject row : rows) out.put(row);
        return out;
    }

    private static void putNumber(JSONObject obj, String key, Cursor c, int col)
            throws Exception {
        if (c.isNull(col)) {
            obj.put(key, JSONObject.NULL);
        } else {
            obj.put(key, number(c.getDouble(col)));
        }
    }

    private static Object number(double value) {
        if (value == Math.rint(value) && Math.abs(value) < 9.0e15) {
            return (long) value;
        }
        return value;
    }

    static String formatJst(long epochMs) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("Asia/Tokyo"));
        return fmt.format(new Date(epochMs)) + "+09:00";
    }

    static String formatJstDate(long epochMs) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("Asia/Tokyo"));
        return fmt.format(new Date(epochMs));
    }

    private static double sumQuantitySince(SQLiteDatabase db, int sampleType,
                                           long sinceMs) {
        // One value per minute: if two devices recorded the same minute,
        // count it once instead of doubling the steps.
        try (Cursor c = db.rawQuery(
                "SELECT COALESCE(SUM(qty),0) FROM ("
                        + "SELECT MAX(q.quantity) AS qty FROM Samples s "
                        + "JOIN QuantitySamples q ON q.dataId=s.dataId "
                        + "WHERE s.sampleType=? AND s.startDate>=? "
                        + "GROUP BY s.startDate)",
                new String[]{String.valueOf(sampleType),
                        String.valueOf(sinceMs)})) {
            return c.moveToFirst() ? c.getDouble(0) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private static JSONObject latestQuantity(SQLiteDatabase db, int sampleType)
            throws Exception {
        JSONObject out = new JSONObject();
        try (Cursor c = db.rawQuery(
                "SELECT s.startDate, q.quantity FROM Samples s "
                        + "JOIN QuantitySamples q ON q.dataId=s.dataId "
                        + "WHERE s.sampleType=? ORDER BY s.startDate DESC LIMIT 1",
                new String[]{String.valueOf(sampleType)})) {
            if (c.moveToFirst()) {
                out.put("at_jst", formatJst(c.getLong(0)));
                out.put("value", number(c.getDouble(1)));
            }
        } catch (Exception ignored) {
            // Optional signal; absence must not fail the whole extraction.
        }
        return out;
    }

    private static JSONObject latestCharge(SQLiteDatabase db) throws Exception {
        JSONObject out = latestQuantity(db, 17001);
        try (Cursor c = db.rawQuery(
                "SELECT k.key, v.numericalValue FROM Samples s "
                        + "JOIN ExtraDataValues v ON v.objectId=s.dataId "
                        + "JOIN ExtraDataKeys k ON k.keyId=v.keyId "
                        + "WHERE s.sampleType=17001 AND k.key IN "
                        + "('mentalCharge','physicalCharge') "
                        + "AND s.startDate=(SELECT MAX(startDate) FROM Samples "
                        + "WHERE sampleType=17001)",
                null)) {
            while (c.moveToNext()) {
                out.put(c.getString(0), number(c.getDouble(1)));
            }
        } catch (Exception ignored) {
            // Optional signal.
        }
        return out;
    }
}
