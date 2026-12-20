package app.muselink.amazfit;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.util.Log;

public class HealthJobService extends JobService {
    @Override
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            boolean reschedule;
            try {
                HealthSender.sendOnce(this);
                reschedule = false;
            } catch (HealthSender.ConfigException e) {
                // Missing or invalid settings: retrying with backoff cannot
                // fix it, so just wait for the next period.
                reschedule = false;
            } catch (Throwable t) {
                // Catch Errors too, so jobFinished is always called.
                // wantsReschedule=true: JobScheduler retries with the
                // exponential backoff set in HealthSender.schedule().
                Log.w("MuseLink", "job failed: " + t.getClass().getSimpleName());
                reschedule = true;
            }
            jobFinished(params, reschedule);
        }, "muselink-send").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        // The running su helper is not interrupted; ask for a retry so the
        // system runs the job again later.
        return true;
    }
}
