package org.cinematic.evaluation;

import android.content.Context;
import com.google.android.gms.common.moduleinstall.ModuleInstall;
import com.google.android.gms.tasks.Tasks;

public final class DetectorFactory {
    public static Detector create(Context context, String mode) {
        var condition = MlkitCondition.fromMode(mode);
        var performanceMode = condition.fast ? "FAST" : "ACCURATE";
        var id = "mlkit-play-17.1.0-" + performanceMode
            + "-min" + condition.minimumFaceSize + "-no-tracking";
        return MlkitDetector.create(condition, id, sdk -> {
            var availability = Tasks.await(ModuleInstall.getClient(context).areModulesAvailable(sdk));
            if (!availability.areModulesAvailable()) {
                throw new Detector.NotReadyException();
            }
        });
    }
}
