package app.muselink.amazfit;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                && HealthSender.enabled(context)) {
            try {
                HealthSender.schedule(context);
            } catch (Exception ignored) {
                // The persisted job may already be scheduled; the next
                // manual open of the app shows the current status.
            }
        }
    }
}
