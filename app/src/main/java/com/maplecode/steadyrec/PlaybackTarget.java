package com.maplecode.steadyrec;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import java.text.Collator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Package selection shared by the video and audio-only workflows. */
final class PlaybackTarget {
    private PlaybackTarget() {}

    @SuppressWarnings("deprecation")
    static List<Target> availableTargets(Context context) {
        PackageManager pm = context.getPackageManager();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        LinkedHashMap<String, Target> apps = new LinkedHashMap<>();
        for (ResolveInfo activity : pm.queryIntentActivities(launcher, 0)) {
            if (activity.activityInfo == null) continue;
            String name = activity.activityInfo.packageName;
            if (apps.containsKey(name)) continue;
            int uid = verifiedUid(context, name);
            if (uid >= 0) apps.put(name, new Target(name, activity.activityInfo.applicationInfo.loadLabel(pm).toString()));
        }
        ArrayList<Target> result = new ArrayList<>(apps.values());
        Collator cmp = Collator.getInstance();
        result.sort((a, b) -> { int order = cmp.compare(a.label, b.label); return order != 0 ? order : a.name.compareTo(b.name); });
        return result;
    }

    @SuppressWarnings("deprecation")
    static int verifiedUid(Context context, String name) {
        if (name == null || name.equals(context.getPackageName())) return -1;
        PackageManager pm = context.getPackageManager();
        try {
            PackageInfo info = pm.getPackageInfo(name, 0);
            ApplicationInfo app = info.applicationInfo;
            if (app == null || !app.enabled) return -1;
            return AppAudioRules.uniqueTarget(name, app.uid, android.os.Process.myUid(),
                    info.sharedUserId, pm.getPackagesForUid(app.uid)) ? app.uid : -1;
        } catch (PackageManager.NameNotFoundException | SecurityException inaccessible) {
            return -1;
        }
    }

    @SuppressWarnings("deprecation")
    static String appLabel(Context context, String name) {
        if (name == null) return null;
        try {
            PackageManager pm = context.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(name, 0)).toString();
        } catch (PackageManager.NameNotFoundException | SecurityException inaccessible) { return null; }
    }

    /** Best-effort orientation declared by the selected app's activities; never a permission check. */
    @SuppressWarnings("deprecation")
    static int orientationHint(Context context, String packageName) {
        if (packageName == null) return OrientationPolicy.UNKNOWN;
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(packageName, PackageManager.GET_ACTIVITIES);
            ActivityInfo[] activities = info.activities;
            if (activities == null || activities.length == 0) return OrientationPolicy.UNKNOWN;
            int[] values = new int[activities.length];
            for (int i = 0; i < activities.length; i++) values[i] = activities[i].screenOrientation;
            return OrientationPolicy.declaredHint(values);
        } catch (PackageManager.NameNotFoundException | SecurityException inaccessible) {
            return OrientationPolicy.UNKNOWN;
        }
    }

    static final class Target {
        final String name, label;
        Target(String name, String label) { this.name = name; this.label = label; }
    }
}
