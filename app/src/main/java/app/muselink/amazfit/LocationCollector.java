package app.muselink.amazfit;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Collects the phone's current location to send alongside health data.
 * Prefers a recent last-known fix; otherwise requests one fresh update
 * (GPS/network) with a short timeout. Location goes only to the user's
 * own configured endpoint, together with the health payload.
 */
final class LocationCollector {
    private LocationCollector() {
    }

    static boolean hasPermission(Context context) {
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    static JSONObject collect(Context context) {
        JSONObject out = new JSONObject();
        try {
            if (!hasPermission(context)) {
                out.put("error", "位置情報の許可がありません");
                return out;
            }
            LocationManager manager = (LocationManager)
                    context.getSystemService(Context.LOCATION_SERVICE);
            if (manager == null) {
                out.put("error", "LocationManagerがありません");
                return out;
            }
            Location best = lastKnown(manager);
            long ageMs = best == null ? Long.MAX_VALUE
                    : System.currentTimeMillis() - best.getTime();
            if (ageMs > 5 * 60 * 1000L) {
                Location fresh = requestSingle(manager, 10);
                if (fresh != null) best = fresh;
            }
            if (best == null) {
                out.put("error", "位置を取得できませんでした");
                return out;
            }
            out.put("latitude", best.getLatitude());
            out.put("longitude", best.getLongitude());
            if (best.hasAccuracy()) out.put("accuracy_m", (double) best.getAccuracy());
            out.put("provider", best.getProvider());
            out.put("at_jst", formatJst(best.getTime()));
            out.put("age_sec",
                    Math.max(0, (System.currentTimeMillis() - best.getTime()) / 1000));
        } catch (Exception e) {
            try {
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
                // Return whatever we have.
            }
        }
        return out;
    }

    private static Location lastKnown(LocationManager manager) {
        Location best = null;
        for (String provider : new String[]{
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER}) {
            try {
                Location location = manager.getLastKnownLocation(provider);
                if (location != null
                        && (best == null || location.getTime() > best.getTime())) {
                    best = location;
                }
            } catch (Exception ignored) {
                // Provider may not exist on this device.
            }
        }
        return best;
    }

    private static Location requestSingle(LocationManager manager, int timeoutSec) {
        final Location[] result = new Location[1];
        CountDownLatch latch = new CountDownLatch(1);
        HandlerThread thread = new HandlerThread("muselink-location");
        thread.start();
        LocationListener listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                result[0] = location;
                latch.countDown();
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {
            }

            @Override
            public void onProviderEnabled(String provider) {
            }

            @Override
            public void onProviderDisabled(String provider) {
            }
        };
        try {
            boolean requested = false;
            for (String provider : new String[]{
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER}) {
                try {
                    if (manager.isProviderEnabled(provider)) {
                        manager.requestLocationUpdates(
                                provider, 0, 0, listener,
                                thread.getLooper());
                        requested = true;
                    }
                } catch (Exception ignored) {
                    // Try the next provider.
                }
            }
            if (requested) {
                latch.await(timeoutSec, TimeUnit.SECONDS);
            }
        } catch (Exception ignored) {
            // Fall through with no fresh fix.
        } finally {
            try {
                manager.removeUpdates(listener);
            } catch (Exception ignored) {
                // Nothing to remove.
            }
            thread.quitSafely();
        }
        return result[0];
    }

    private static String formatJst(long epochMs) {
        SimpleDateFormat format =
                new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss+09:00", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("Asia/Tokyo"));
        return format.format(new Date(epochMs));
    }
}
