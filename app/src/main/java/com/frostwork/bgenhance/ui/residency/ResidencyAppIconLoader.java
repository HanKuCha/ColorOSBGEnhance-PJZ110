package com.frostwork.bgenhance.ui.residency;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;
import android.util.LruCache;
import android.widget.ImageView;
import com.frostwork.bgenhance.R;
import com.frostwork.bgenhance.residency.model.AppInstanceKey;
import com.frostwork.bgenhance.residency.model.AppResidencyPolicy;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Loads application icons asynchronously with clone/profile badging and shared caching. */
public final class ResidencyAppIconLoader implements AutoCloseable {
    private static final int CACHE_ENTRIES = 256;
    private static final String KEY_SEPARATOR = "\u0000";
    private static final LruCache<String, Drawable.ConstantState> SHARED_CACHE =
            new LruCache<>(CACHE_ENTRIES);

    private final Context appContext;
    private final PackageManager packageManager;
    private final int currentUserId;
    private final ExecutorService executor = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "ResidencyIconLoader");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean closed;

    public ResidencyAppIconLoader(Context context) {
        this.appContext = Objects.requireNonNull(context, "context").getApplicationContext();
        this.packageManager = this.appContext.getPackageManager();
        this.currentUserId = Process.myUid() / AppInstanceKey.PER_USER_RANGE;
    }

    public void bind(ImageView imageView, String packageName) {
        bind(imageView, packageName, AppResidencyPolicy.PRIMARY_USER_ID);
    }

    public void bind(ImageView imageView, String packageName, int userId) {
        Objects.requireNonNull(imageView, "imageView");
        Objects.requireNonNull(packageName, "packageName");
        String requestKey = packageName + KEY_SEPARATOR + userId;
        Object currentTag = imageView.getTag(R.id.tag_residency_icon_request);
        Drawable.ConstantState cached = SHARED_CACHE.get(requestKey);
        if (cached != null) {
            imageView.setTag(R.id.tag_residency_icon_request, requestKey);
            if (!requestKey.equals(currentTag) || imageView.getDrawable() == null) {
                imageView.setImageDrawable(cached.newDrawable(imageView.getResources()));
            }
            return;
        }
        if (requestKey.equals(currentTag) && imageView.getDrawable() != null) {
            return;
        }
        imageView.setTag(R.id.tag_residency_icon_request, requestKey);
        imageView.setImageResource(R.drawable.ic_residency_app);
        if (closed) return;
        executor.execute(() -> {
            if (closed || !requestKey.equals(imageView.getTag(R.id.tag_residency_icon_request))) {
                return;
            }
            Drawable icon = loadIcon(packageName, userId);
            if (icon == null || closed) return;
            Drawable.ConstantState state = icon.getConstantState();
            if (state != null) {
                SHARED_CACHE.put(requestKey, state);
            }
            imageView.post(() -> {
                if (closed) return;
                Object request = imageView.getTag(R.id.tag_residency_icon_request);
                if (requestKey.equals(request)) {
                    imageView.setImageDrawable(state != null
                            ? state.newDrawable(imageView.getResources())
                            : icon);
                }
            });
        });
    }

    private Drawable loadIcon(String packageName, int userId) {
        if (userId >= 0 && userId != currentUserId) {
            Drawable profileIcon = loadProfileBadgedIcon(packageName, userId);
            if (profileIcon != null) return profileIcon;
        }
        try {
            return packageManager.getApplicationIcon(packageName);
        } catch (PackageManager.NameNotFoundException | RuntimeException exception) {
            return null;
        }
    }

    private Drawable loadProfileBadgedIcon(String packageName, int userId) {
        UserManager userManager = appContext.getSystemService(UserManager.class);
        LauncherApps launcherApps = appContext.getSystemService(LauncherApps.class);
        if (userManager == null || launcherApps == null) return null;
        List<UserHandle> profiles;
        try {
            profiles = userManager.getUserProfiles();
        } catch (RuntimeException ignored) {
            return null;
        }
        for (UserHandle profile : profiles) {
            if (profile == null || profile.equals(Process.myUserHandle())) continue;
            try {
                ApplicationInfo info = launcherApps.getApplicationInfo(packageName, 0, profile);
                if (info == null || info.uid < 0) continue;
                int actualUser = AppInstanceKey.fromUid(info.packageName, info.uid).userId();
                if (actualUser != userId) continue;
                List<LauncherActivityInfo> activities =
                        launcherApps.getActivityList(packageName, profile);
                if (activities != null && !activities.isEmpty()) {
                    Drawable badged = activities.get(0).getBadgedIcon(0);
                    if (badged != null) return badged;
                }
                Drawable base = info.loadIcon(packageManager);
                if (base != null) {
                    return packageManager.getUserBadgedIcon(base, profile);
                }
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
                // Continue checking other profiles.
            }
        }
        return null;
    }

    public void cancel(ImageView imageView) {
        imageView.setTag(R.id.tag_residency_icon_request, null);
        imageView.setImageResource(R.drawable.ic_residency_app);
    }

    @Override
    public void close() {
        closed = true;
        executor.shutdownNow();
    }
}
