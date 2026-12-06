package org.cinematic.evaluation;

import android.content.Context;
import com.google.android.gms.common.moduleinstall.ModuleInstall;
import com.google.android.gms.tasks.Tasks;

public final class DetectorFactory {
    public static Detector create(Context context, String mode) {
        if (!"FAST".equals(mode) && !"ACCURATE".equals(mode)) {
            throw new IllegalArgumentException("mode");
        }
        var condition = MlkitCondition.fromMode(mode);
        return MlkitDetector.create(condition, "mlkit-play-17.1.0-" + mode + "-min0.1-no-tracking", sdk -> {
            var availability = Tasks.await(ModuleInstall.getClient(context).areModulesAvailable(sdk));
            if (!availability.areModulesAvailable()) {
                throw new Detector.NotReadyException();
            }
        });
    }
}
