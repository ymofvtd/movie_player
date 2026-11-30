package local.mycinema.android;

import android.app.job.JobParameters;
import android.app.job.JobService;

import java.util.concurrent.Future;

public final class ProgressSyncJob extends JobService {
    private Future<?> task;

    @Override public boolean onStartJob(JobParameters parameters) {
        DeviceSync sync = DeviceSync.get(this);
        task = CinemaConnection.REQUESTS.submit(() -> {
            boolean retry = !sync.syncPending();
            if (!Thread.currentThread().isInterrupted()) jobFinished(parameters, retry);
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters parameters) {
        if (task != null) task.cancel(true);
        return true;
    }
}
