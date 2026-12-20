package app.muselink.amazfit;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import java.security.SecureRandom;

/**
 * Settings, scheduling, extraction orchestration and HTTPS delivery.
 *
 * The endpoint (which contains the receiver's secret path suffix) is entered
 * by the user in the app and kept only in SharedPreferences. It is never
 * compiled into the APK or committed to source control.
 */
public final class HealthSender {
    public static final String ZEPP_DB_DIR =
            "/data/data/com.huami.watch.hmwatchmanager/databases";
    public static final int JOB_ID = 1001;
    public static final int DEFAULT_INTERVAL_MINUTES = 30;
    public static final int DAYS = 7;

    private static final String PREFS = "health_sender";
    private static final String KEY_ENDPOINT = "endpoint";
    private static final String KEY_ENCRYPTION_KEY = "encryption_key";
    private static final String KEY_INTERVAL = "interval_minutes";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_LAST_STATUS = "last_status";
    private static final String KEY_LAST_AT = "last_at_ms";

    private HealthSender() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String endpoint(Context context) {
        return prefs(context).getString(KEY_ENDPOINT, "");
    }

    public static String encryptionKey(Context context) {
        return prefs(context).getString(KEY_ENCRYPTION_KEY, "");
    }

    public static int intervalMinutes(Context context) {
        return Math.max(15, prefs(context).getInt(
                KEY_INTERVAL, DEFAULT_INTERVAL_MINUTES));
    }

    public static boolean enabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static String lastStatus(Context context) {
        SharedPreferences p = prefs(context);
        long at = p.getLong(KEY_LAST_AT, 0);
        String status = p.getString(KEY_LAST_STATUS, "まだ送信していません");
        if (at <= 0) return status;
        return Extractor.formatJst(at) + "\n" + status;
    }

    public static void saveSettings(Context context, String endpoint, int interval,
            String encryptionKey) {
        prefs(context).edit()
                // A URL never contains whitespace. The input field wraps long
                // URLs over several lines, so drop any newline or space that
                // was typed or pasted in, not only the ends.
                .putString(KEY_ENDPOINT, endpoint.replaceAll("\\s+", ""))
                .putInt(KEY_INTERVAL, Math.max(15, interval))
                .putString(KEY_ENCRYPTION_KEY,
                        encryptionKey.replaceAll("\\s+", ""))
                .apply();
    }

    public static void schedule(Context context) {
        JobScheduler scheduler =
                (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler == null) throw new IllegalStateException("JobScheduler unavailable");
        long intervalMs = TimeUnit.MINUTES.toMillis(intervalMinutes(context));
        JobInfo job = new JobInfo.Builder(
                JOB_ID, new ComponentName(context, HealthJobService.class))
                .setPeriodic(intervalMs)
                .setPersisted(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(TimeUnit.MINUTES.toMillis(5),
                        JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build();
        int result = scheduler.schedule(job);
        if (result != JobScheduler.RESULT_SUCCESS) {
            throw new IllegalStateException("JobScheduler.schedule failed: " + result);
        }
        prefs(context).edit().putBoolean(KEY_ENABLED, true).apply();
    }

    public static void cancel(Context context) {
        JobScheduler scheduler =
                (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler != null) scheduler.cancel(JOB_ID);
        prefs(context).edit().putBoolean(KEY_ENABLED, false).apply();
    }

    /**
     * A failure that retrying cannot fix: the endpoint is missing or invalid.
     * The periodic job does not back off and retry on this; it waits for the
     * next period (the user has to fix the settings first).
     */
    public static final class ConfigException extends IllegalStateException {
        ConfigException(String message) {
            super(message);
        }
    }

    private static final String TAG = "MuseLink";

    /** Only one extraction/send at a time ("send now" vs the periodic job). */
    private static final ReentrantLock SEND_LOCK = new ReentrantLock();

    /** Extracts and sends once. Returns a short human-readable status. */
    public static String sendOnce(Context context) {
        if (!SEND_LOCK.tryLock()) {
            return "別の送信が実行中のため、今回は見送りました";
        }
        String endpoint = endpoint(context);
        try {
            URL url = validatedEndpoint(endpoint);
            // Check the key before the (slow, root) extraction.
            byte[] key = encryptionKeyBytes(context);

            JSONObject payload;
            try {
                payload = extract(context);
            } catch (Exception extractFailure) {
                // Root can be unavailable until the phone is unlocked after
                // a reboot (the grant prompt is never seen). Still send a
                // location-only heartbeat so the receiver can tell "phone
                // alive, DB unreadable" from "sender stopped entirely".
                payload = new JSONObject();
                payload.put("extraction_error",
                        String.valueOf(extractFailure.getMessage()));
            }
            payload.put("sender", "muse-link");
            payload.put("location", LocationCollector.collect(context));
            payload.put("sender_version", versionName(context));
            int code = postJson(url, encrypt(key, payload.toString()));
            if (code < 200 || code >= 300) {
                throw new IllegalStateException("送信先がHTTP " + code + "を返しました");
            }
            String method = payload.optString("extraction_method", "unknown");
            String latest = payload.optString("latest_heart_rate_at_jst", "不明");
            String status = "送信できました（HTTP " + code + " / " + method
                    + "）\n最新心拍: " + latest;
            recordStatus(context, status);
            Log.i(TAG, "sent: HTTP " + code + " / " + method);
            return status;
        } catch (Exception e) {
            // The endpoint holds the receiver's secret path. Exception texts
            // (URL errors and the like) can contain it, and the status is
            // shown as selectable text and kept in prefs, so mask it. The
            // original exception is not chained for the same reason.
            String status = "送信失敗: " + redact(e.getMessage(), endpoint);
            recordStatus(context, status);
            Log.w(TAG, status);
            if (e instanceof ConfigException) throw new ConfigException(status);
            throw new IllegalStateException(status);
        } finally {
            SEND_LOCK.unlock();
        }
    }

    /** versionName from AndroidManifest.xml, so it is kept in one place. */
    private static String versionName(Context context) {
        try {
            return context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static URL validatedEndpoint(String endpoint) {
        if (endpoint.isEmpty()) {
            throw new ConfigException("送信先URLが未設定です");
        }
        URL url;
        try {
            url = new URL(endpoint);
        } catch (MalformedURLException e) {
            throw new ConfigException("送信先URLの形式が正しくありません");
        }
        if (!"https".equalsIgnoreCase(url.getProtocol())) {
            throw new ConfigException("送信先はHTTPS URLにしてください");
        }
        return url;
    }

    /** Masks the endpoint and its secret path in a message. */
    static String redact(String message, String endpoint) {
        if (message == null) return "";
        if (endpoint == null || endpoint.isEmpty()) return message;
        String out = message.replace(endpoint, "<送信先>");
        try {
            String path = new URL(endpoint).getPath();
            if (path != null && path.length() > 1) out = out.replace(path, "<送信先のパス>");
        } catch (Exception ignored) {
            // Not a URL: the full-string replacement above is all we can do.
        }
        return out;
    }

    private static void recordStatus(Context context, String status) {
        prefs(context).edit()
                .putString(KEY_LAST_STATUS, status)
                .putLong(KEY_LAST_AT, System.currentTimeMillis())
                .apply();
    }

    private static final class DbLocation {
        final String dir;
        final String suMode;

        DbLocation(String dir, String suMode) {
            this.dir = dir;
            this.suMode = suMode;
        }
    }

    /**
     * Finds Zepp's database directory. The usual path is
     * /data/data/com.huami.watch.hmwatchmanager/databases, but cloned /
     * work-profile installs live under /data/user/<id>/..., and some root
     * setups hide /data/data from an app's mount namespace unless su is
     * asked for the global namespace (--mount-master / -mm).
     */
    private static DbLocation discoverDbLocation() throws Exception {
        String pkg = "com.huami.watch.hmwatchmanager";
        String script =
                "found=; "
                + "for d in /data/data/" + pkg + "/databases "
                + "/data/user/*/" + pkg + "/databases "
                + "/data/user_de/*/" + pkg + "/databases; do "
                + "if ls \"$d\"/HealthMatrix_*.db >/dev/null 2>&1; then "
                + "echo \"DIR=$d\"; found=1; break; fi; done; "
                + "if [ -z \"$found\" ]; then "
                + "find /data/data /data/user /data/user_de -maxdepth 5 "
                + "-name 'HealthMatrix_*.db' 2>/dev/null | head -5 | "
                + "while read f; do echo \"DIR=$(dirname \"$f\")\"; done; fi; "
                + "pm list packages 2>/dev/null | grep -iE 'huami|zepp|amazfit' "
                + "| sed 's/^/PKG=/'";
        StringBuilder diagnostics = new StringBuilder();
        for (String mode : new String[]{"", "--mount-master", "-mm"}) {
            try {
                CommandResult result = runSu(script, mode, 60);
                String packages = "";
                for (String line : result.stdout.split("\\R")) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("DIR=")) {
                        return new DbLocation(trimmed.substring(4), mode);
                    }
                    if (trimmed.startsWith("PKG=")) {
                        packages += trimmed.substring(4) + " ";
                    }
                }
                diagnostics.append("[su").append(mode.isEmpty() ? "" : " " + mode)
                        .append("] packages: ")
                        .append(packages.isEmpty() ? "(none)" : packages.trim())
                        .append(" ");
            } catch (Exception e) {
                diagnostics.append("[su").append(mode.isEmpty() ? "" : " " + mode)
                        .append("] ").append(e.getMessage()).append(" ");
            }
        }
        throw new IllegalStateException(
                "HealthMatrix_*.dbが見つかりません。" + diagnostics);
    }

    private static JSONObject extract(Context context) throws Exception {
        DbLocation location = discoverDbLocation();
        try {
            JSONObject result = extractAsRoot(context, location);
            result.put("db_dir", location.dir);
            return result;
        } catch (Exception directFailure) {
            // Fallback for devices where opening the WAL database read-only
            // in place fails: copy the database files to the app cache,
            // extract there, then delete the copies. This copies ~199MB
            // locally, so it is only a fallback, never the normal path.
            try {
                JSONObject result = extractViaCopy(context, location);
                result.put("db_dir", location.dir);
                return result;
            } catch (Exception copyFailure) {
                throw new IllegalStateException(
                        "root直接読み取り失敗: " + directFailure.getMessage()
                                + " / コピー経由も失敗: " + copyFailure.getMessage(),
                        copyFailure);
            }
        }
    }

    private static JSONObject extractAsRoot(Context context, DbLocation location)
            throws Exception {
        String apk = context.getPackageCodePath();
        String command = "CLASSPATH=" + shellQuote(apk)
                + " app_process /system/bin "
                + "app.muselink.amazfit.RootExtractor "
                + shellQuote(location.dir) + " " + DAYS
                + "; rc=$?; " + restoreOwnershipScript(location.dir)
                + "; exit $rc";
        CommandResult result = runSu(command, location.suMode, 90);
        if (result.exitCode != 0) {
            throw new IllegalStateException(
                    "RootExtractor exit " + result.exitCode + ": " + tail(result.stderr));
        }
        return new JSONObject(result.stdout.trim());
    }

    /**
     * Opening a WAL database as root, even read-only, can make SQLite create
     * the -wal / -shm files when they are missing. Files created by the root
     * helper are owned by root, and Zepp (a normal app uid) then cannot write
     * its own database, which stops syncing. After every root read, hand any
     * root-owned file of the databases we open back to the owner of the
     * databases directory. Such files may also carry root's SELinux label,
     * which Zepp cannot open even once the owner is right, so restorecon
     * puts the label back from policy (and is skipped where it is missing).
     * Output is discarded so stdout stays pure JSON.
     */
    private static String restoreOwnershipScript(String dir) {
        String d = shellQuote(dir);
        return "o=$(stat -c %u:%g " + d + " 2>/dev/null); "
                + "if [ -n \"$o\" ]; then "
                + "for f in " + d + "/HealthMatrix_* " + d + "/RestHeartDb* "
                + d + "/origin_db_*; do "
                + "[ -e \"$f\" ] || continue; "
                + "if [ \"$(stat -c %u \"$f\")\" = 0 ]; then "
                + "chown \"$o\" \"$f\" >/dev/null 2>&1; "
                + "restorecon \"$f\" >/dev/null 2>&1; fi; "
                + "done; fi";
    }

    private static JSONObject extractViaCopy(Context context, DbLocation location)
            throws Exception {
        CommandResult listing = runSu(
                "ls -1 " + shellQuote(location.dir), location.suMode, 30);
        if (listing.exitCode != 0) {
            throw new IllegalStateException("DB一覧取得失敗: " + tail(listing.stderr));
        }
        List<String> names = new ArrayList<>();
        for (String line : listing.stdout.split("\\R")) {
            String name = line.trim();
            if (isWantedDbFile(name)) names.add(name);
        }
        if (names.isEmpty()) {
            throw new IllegalStateException("ZeppのDBファイルが見つかりません");
        }

        File copyDir = new File(context.getCacheDir(), "health-copy");
        deleteRecursively(copyDir);
        if (!copyDir.mkdirs()) {
            throw new IllegalStateException("コピー先を作れません: " + copyDir);
        }
        try {
            // Copy, then check that no source file changed size or mtime
            // while copying (Zepp may write in between, which would leave
            // a .db and -wal from different moments). Retry up to 3 times.
            // The copies are then given to this app's uid so the app process
            // can open them and create its own -shm next to them.
            StringBuilder copy = new StringBuilder();
            StringBuilder sources = new StringBuilder();
            for (String name : names) {
                String src = shellQuote(location.dir + "/" + name);
                if (copy.length() > 0) copy.append(" && ");
                copy.append("cp ").append(src).append(' ')
                        .append(shellQuote(new File(copyDir, name).getAbsolutePath()));
                sources.append(' ').append(src);
            }
            String stat = "stat -c '%n %s %Y'" + sources;
            int uid = android.os.Process.myUid();
            String cmd = "i=0; while [ $i -lt 3 ]; do "
                    + "b=$(" + stat + "); " + copy + " || exit 2; "
                    + "a=$(" + stat + "); "
                    + "[ \"$b\" = \"$a\" ] && break; i=$((i+1)); done; "
                    + "[ $i -lt 3 ] || { echo 'source changed during copy' >&2; exit 3; }; "
                    + "chown -R " + uid + ":" + uid + " "
                    + shellQuote(copyDir.getAbsolutePath());
            CommandResult copied = runSu(cmd, location.suMode, 300);
            if (copied.exitCode != 0) {
                throw new IllegalStateException("DBコピー失敗: " + tail(copied.stderr));
            }
            JSONObject result = Extractor.extract(copyDir, DAYS);
            result.put("extraction_method", "root-copy-fallback");
            return result;
        } finally {
            deleteRecursively(copyDir);
        }
    }

    private static boolean isWantedDbFile(String name) {
        // -shm is shared memory for live readers, not data: copying it can
        // only make the copy inconsistent, and SQLite rebuilds it.
        if (name.endsWith("-shm")) return false;
        if (name.startsWith("HealthMatrix_")
                && (name.endsWith(".db") || name.endsWith(".db-wal"))) {
            return true;
        }
        if (name.startsWith("origin_db_")) return true;
        return name.equals("RestHeartDb")
                || name.equals("RestHeartDb-wal")
                || name.equals("RestHeartDb-journal");
    }

    /**
     * Returns null when the key is usable (or empty = plaintext), otherwise
     * a short message for the user. Checked on save and before each send.
     */
    public static String encryptionKeyProblem(String keyB64) {
        if (keyB64 == null || keyB64.isEmpty()) return null;
        return decodeKey(keyB64) == null
                ? "暗号化キーの形式が違います（32バイトをbase64にしたもの）" : null;
    }

    private static byte[] decodeKey(String keyB64) {
        try {
            byte[] key = Base64.decode(keyB64, Base64.DEFAULT);
            return key.length == 32 ? key : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The key as bytes, null for plaintext. A malformed key is a settings
     * problem that retrying cannot fix, so it is a ConfigException.
     */
    private static byte[] encryptionKeyBytes(Context context) {
        String keyB64 = encryptionKey(context);
        if (keyB64.isEmpty()) return null;
        String problem = encryptionKeyProblem(keyB64);
        if (problem != null) throw new ConfigException(problem);
        return decodeKey(keyB64);
    }

    /**
     * AES-256-GCM envelope so the receiver stores ciphertext only.
     * Key is a base64 32-byte key entered by the user; null = plaintext
     * (legacy). Envelope: {"enc":"aes-256-gcm","iv":b64,"data":b64}.
     */
    private static String encrypt(byte[] key, String json) throws Exception {
        if (key == null) return json;
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, iv));
        byte[] data = cipher.doFinal(json.getBytes(StandardCharsets.UTF_8));
        JSONObject envelope = new JSONObject();
        envelope.put("enc", "aes-256-gcm");
        envelope.put("iv", Base64.encodeToString(iv, Base64.NO_WRAP));
        envelope.put("data", Base64.encodeToString(data, Base64.NO_WRAP));
        return envelope.toString();
    }

    private static int postJson(URL url, String json) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (in != null) {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    while (reader.readLine() != null) {
                        // Drain so the connection can close cleanly.
                    }
                }
            }
            return code;
        } finally {
            conn.disconnect();
        }
    }

    private static final class CommandResult {
        final int exitCode;
        final String stdout;
        final String stderr;

        CommandResult(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }

    private static CommandResult runSu(String command, int timeoutSeconds)
            throws Exception {
        return runSu(command, "", timeoutSeconds);
    }

    private static CommandResult runSu(String command, String suMode,
                                       int timeoutSeconds) throws Exception {
        List<String> argv = new ArrayList<>();
        argv.add("su");
        if (!suMode.isEmpty()) argv.add(suMode);
        argv.add("-c");
        argv.add(command);
        Process process = new ProcessBuilder(argv).start();
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Thread outThread = drain(process.getInputStream(), stdout);
        Thread errThread = drain(process.getErrorStream(), stderr);
        boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new IllegalStateException("suコマンドがタイムアウトしました");
        }
        outThread.join(5000);
        errThread.join(5000);
        return new CommandResult(
                process.exitValue(), stdout.toString(), stderr.toString());
    }

    private static Thread drain(InputStream in, StringBuilder sink) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (sink) {
                        sink.append(line).append('\n');
                    }
                }
            } catch (Exception ignored) {
                // The exit code and the other stream carry the failure.
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static String tail(String text) {
        if (text == null) return "";
        String trimmed = text.trim();
        return trimmed.length() <= 500
                ? trimmed : trimmed.substring(trimmed.length() - 500);
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
