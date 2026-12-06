package org.cinematic.evaluation;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.os.SystemClock;
import java.io.File;
import java.io.FileWriter;

/** Default synthetic entry point; explicit hash-bound opt-in for staged private evaluation pixels. */
public final class SyntheticRunner extends Instrumentation {
    interface PlayRun {
        Bundle run(Context context, Bundle arguments);
    }

    private Bundle arguments;
    @Override public void onCreate(Bundle args) { super.onCreate(args); arguments = args; start(); }
    @Override public void onStart() {
        if ("true".equals(arguments.getString("playContinuousApproved"))) {
            runPlayContinuous();
            return;
        }
        Bundle status = new Bundle();
        Bitmap bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.BLACK);
        bitmap.setHasAlpha(false);
        try {
            if ("true".equals(arguments.getString("datasetRunApproved"))) {
                status.putString("result", PrivateDatasetRun.run(getTargetContext(), arguments));
                finish(-1, status);
                return;
            }
            if (!"true".equals(arguments.getString("syntheticRunApproved"))) {
                throw new IllegalStateException("Synthetic evaluation run not approved");
            }
            String mode = arguments.getString("mode", "FAST");
            File resultFile = new File(getTargetContext().getFilesDir(),
                mode.equals("ACCURATE_MIN005") ? "synthetic-accurate-min005-results.jsonl" : "synthetic-results.jsonl");
            if (mode.equals("ACCURATE_MIN005") && !resultFile.createNewFile())
                throw new IllegalArgumentException("Candidate result already exists");
            long start = SystemClock.elapsedRealtimeNanos();
            try (Detector detector = DetectorFactory.create(getTargetContext(), mode);
                 FileWriter writer = new FileWriter(resultFile)) {
                long init = SystemClock.elapsedRealtimeNanos() - start;
                for (int i = 0; i < 11; i++) {
                    var row = Measurement.run(detector, bitmap, "synthetic-black", i == 0 ? "first-call" : "warm", i, init);
                    writer.write(row + "\n");
                    if (!"SUCCESS".equals(row.getString("status"))) throw new IllegalStateException("Detection did not succeed");
                }
            }
            status.putString("result", "synthetic-only; real accuracy and device performance NOT_MEASURED");
            finish(-1, status);
        } catch (Exception e) {
            status.putString("error_type", e.getClass().getSimpleName());
            finish(0, status);
        } finally { bitmap.recycle(); }
    }

    private void runPlayContinuous() {
        Bundle status;
        try {
            if (!"org.cinematic.evaluation.mlkitplay".equals(getTargetContext().getPackageName())) {
                throw new IllegalArgumentException("flavor");
            }
            // 実装クラスは Play 版テスト APK にだけ収録される。
            var runner = Class.forName("org.cinematic.evaluation.PlayContinuousRun")
                .asSubclass(PlayRun.class).getDeclaredConstructor().newInstance();
            status = runner.run(getTargetContext(), arguments);
        } catch (Exception e) {
            status = new Bundle();
            status.putString("status", "FAILED");
            status.putString("error_type", e.getClass().getSimpleName());
            status.putLong("inference_count", 0);
        }
        String state = status.getString("status");
        finish("READY".equals(state) || "SUCCESS".equals(state) ? -1 : 0, status);
    }
}
