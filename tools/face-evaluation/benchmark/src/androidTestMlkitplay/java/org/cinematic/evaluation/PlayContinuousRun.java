package org.cinematic.evaluation;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.SystemClock;
import com.google.android.gms.common.moduleinstall.ModuleInstall;
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.face.FaceDetection;
import com.google.mlkit.vision.face.FaceDetectorOptions;
import java.io.File;
import java.util.concurrent.TimeUnit;

/** Play 版の固定画像評価。モジュール導入と連続推論は別々に起動する。 */
public final class PlayContinuousRun implements SyntheticRunner.PlayRun {
    @Override public Bundle run(Context context, Bundle arguments) {
        Bundle result = new Bundle();
        result.putLong("inference_count", 0);
        result.putLong("frames_with_faces", 0);
        result.putLong("total_faces", 0);
        try {
            switch (arguments.getString("action", "")) {
                case "prepare" -> prepare(context, result);
                case "run" -> runWindow(context, arguments, result);
                default -> throw new IllegalArgumentException("action");
            }
        } catch (Exception e) {
            result.putString("status", "FAILED");
            result.putString("error_type", e.getClass().getSimpleName());
        }
        return result;
    }

    private void prepare(Context context, Bundle result) throws Exception {
        var installer = ModuleInstall.getClient(context);
        try (var sdk = FaceDetection.getClient(new FaceDetectorOptions.Builder().build())) {
            if (!Tasks.await(installer.areModulesAvailable(sdk), 30, TimeUnit.SECONDS).areModulesAvailable()) {
                var request = ModuleInstallRequest.newBuilder().addApi(sdk).build();
                Tasks.await(installer.installModules(request), 30, TimeUnit.SECONDS);
            }
            boolean available = Tasks.await(installer.areModulesAvailable(sdk), 30, TimeUnit.SECONDS)
                .areModulesAvailable();
            result.putString("status", available ? "READY" : "INSTALL_PENDING");
        }
    }

    private void runWindow(Context context, Bundle arguments, Bundle result) throws Exception {
        int durationSeconds = Integer.parseInt(arguments.getString("durationSeconds", "600"));
        if (durationSeconds <= 0) throw new IllegalArgumentException("durationSeconds");
        result.putInt("duration_seconds", durationSeconds);
        var options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        File input = new File(context.getFilesDir(), "play-continuous.jpg");
        Bitmap bitmap = BitmapFactory.decodeFile(input.getPath(), options);
        if (bitmap == null) throw new IllegalArgumentException("input");
        long count = 0;
        long framesWithFaces = 0;
        long totalFaces = 0;
        long start = 0;
        var installer = ModuleInstall.getClient(context);
        try (Detector detector = MlkitDetector.create(MlkitCondition.fromMode("FAST"),
                "mlkit-play-17.1.0-FAST-min0.1-no-tracking", sdk -> {
                    // 可用性確認が済んだ後は ModuleInstall API を呼ばない。
                    if (!result.containsKey("module_available")) {
                        var availability = Tasks.await(installer.areModulesAvailable(sdk), 30, TimeUnit.SECONDS);
                        if (!availability.areModulesAvailable()) throw new Detector.NotReadyException();
                        result.putBoolean("module_available", true);
                    }
                })) {
            // 最初の呼び出しで存在だけを確認し、以後は同じ画像を順番に処理する。
            start = SystemClock.elapsedRealtimeNanos();
            long duration = TimeUnit.SECONDS.toNanos(durationSeconds);
            while (SystemClock.elapsedRealtimeNanos() - start < duration) {
                int faces = detector.detect(bitmap).size();
                count++;
                if (faces > 0) framesWithFaces++;
                totalFaces += faces;
            }
            result.putString("status", framesWithFaces > 0 ? "SUCCESS" : "INVALID_RUN");
        } finally {
            result.putLong("inference_count", count);
            result.putLong("frames_with_faces", framesWithFaces);
            result.putLong("total_faces", totalFaces);
            if (start != 0) {
                result.putLong("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(
                    SystemClock.elapsedRealtimeNanos() - start));
            }
            bitmap.recycle();
        }
    }
}
