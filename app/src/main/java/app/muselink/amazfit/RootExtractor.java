package app.muselink.amazfit;

import org.json.JSONObject;

import java.io.File;

/**
 * Entry point run as root through app_process, for example:
 *   su -c 'CLASSPATH=/path/to/base.apk app_process /system/bin \
 *       app.muselink.amazfit.RootExtractor /data/data/.../databases 7'
 *
 * Running the extractor itself as root is what lets it open Zepp's private
 * databases in place, read-only, without copying the ~199MB HealthMatrix
 * file on every run. Only the small JSON summary goes to stdout.
 */
public final class RootExtractor {
    private RootExtractor() {
    }

    public static void main(String[] args) {
        try {
            if (args.length < 1) {
                System.err.println("usage: RootExtractor <db-dir> [days]");
                System.exit(2);
            }
            int days = args.length >= 2 ? Integer.parseInt(args[1]) : 7;
            JSONObject result = Extractor.extract(new File(args[0]), days);
            result.put("extraction_method", "root-direct");
            System.out.println(result.toString());
        } catch (Throwable t) {
            System.err.println("RootExtractor failed: " + t);
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }
}
