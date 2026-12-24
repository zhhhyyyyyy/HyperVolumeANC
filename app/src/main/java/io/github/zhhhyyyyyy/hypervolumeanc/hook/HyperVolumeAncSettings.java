package io.github.zhhhyyyyyy.hypervolumeanc.hook;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;

/**
 * Module options published by the settings app.
 *
 * <p>Values are kept in sync through three channels, in order of authority:
 * <ul>
 *   <li>the module provider ({@code content://...config}), read once on start and
 *       then re-read until it succeeds;</li>
 *   <li>the change broadcast the settings app sends whenever an option is saved;</li>
 *   <li>a last-known-good copy cached in this process, which lets a freshly started
 *       (e.g. post-reboot) hooked process use the right values before the provider
 *       is reachable.</li>
 * </ul>
 * The provider is not always reachable when a hooked process starts: right after a
 * reboot the user may still be locked, or the settings app may not have been
 * launched yet. The first read therefore retries with backoff and is also
 * re-attempted when the user unlocks, instead of silently keeping the defaults
 * until someone happens to open the settings app.
 */
final class HyperVolumeAncSettings {
    static final String ACTION_CONFIG_CHANGED =
            "io.github.zhhhyyyyyy.hypervolumeanc.action.CONFIG_CHANGED";
    static final String EXTRA_MODULE_ENABLED = "module_enabled";
    static final String EXTRA_CYCLE_INCLUDE_OFF = "cycle_include_off";
    static final String EXTRA_ISLAND_NOTIFICATION = "island_notification";
    static final String EXTRA_APP_VOLUME_ENTRY = "app_volume_entry";

    private static final String TAG = "HyperVolumeANC";
    private static final Uri CONFIG_URI = Uri.parse("content://io.github.zhhhyyyyyy.hypervolumeanc.config");
    private static final String METHOD_GET = "get";

    /** Last-known-good copy of the options, stored by the hooked process itself. */
    private static final String CACHE_PREFS_NAME = "hypervolumeanc_hook_cache";
    private static final String CACHE_KEY_MODULE_ENABLED = "cache_module_enabled";
    private static final String CACHE_KEY_CYCLE_INCLUDE_OFF = "cache_cycle_include_off";
    private static final String CACHE_KEY_ISLAND_NOTIFICATION = "cache_island_notification";
    private static final String CACHE_KEY_APP_VOLUME_ENTRY = "cache_app_volume_entry";

    private static final long RETRY_INITIAL_MS = 1_000L;
    private static final long RETRY_MAX_MS = 30_000L;

    private static final Object LOCK = new Object();
    private static final Object LOAD_LOCK = new Object();

    private static volatile Context appContext;
    private static volatile Runnable changeListener;
    private static volatile boolean observing;
    /** True once authoritative values came from the provider or a change broadcast. */
    private static volatile boolean loaded;
    private static volatile boolean moduleEnabled = true;
    private static volatile boolean cycleIncludeOff;
    private static volatile boolean islandNotification = true;
    private static volatile boolean appVolumeEntry = true;

    /**
     * Bumped whenever an authoritative value is applied. A provider read captures it
     * when it starts so a late answer cannot overwrite a newer broadcast.
     */
    private static volatile int revision;
    private static volatile boolean loadLoopStarted;

    private HyperVolumeAncSettings() {
    }

    static void attach(Context context, Runnable onChanged) {
        Context application = context.getApplicationContext();
        Context resolved = application == null ? context : application;
        boolean firstAttach;
        synchronized (LOCK) {
            firstAttach = appContext == null;
            appContext = resolved;
            changeListener = onChanged;
        }
        if (!firstAttach) {
            // 已有监听者：把当前值补发给新的监听者。
            notifyChanged();
            return;
        }
        seedFromCache();
        registerReceiver();
        startLoadLoop();
    }

    static boolean moduleEnabled() {
        return moduleEnabled;
    }

    static boolean cycleIncludesOff() {
        return cycleIncludeOff;
    }

    /** 切换降噪 / 通透时是否显示超级岛提示。 */
    static boolean islandNotification() {
        return islandNotification;
    }

    /** 是否在音量条上方显示分应用音量入口（有应用发声时才出现）。 */
    static boolean appVolumeEntryEnabled() {
        return appVolumeEntry;
    }

    // ------------------------------------------------------------ 配置读取

    private static void startLoadLoop() {
        synchronized (LOCK) {
            if (loadLoopStarted) {
                return;
            }
            loadLoopStarted = true;
        }
        Thread loader = new Thread(HyperVolumeAncSettings::loadWithRetry, "hypervolumeanc-options");
        loader.setDaemon(true);
        loader.start();
    }

    /**
     * Reads the provider until it answers once. A provider read can fail while the
     * device is still locked or the settings app cannot be started yet, so retry
     * with backoff instead of falling back to the defaults for good.
     */
    private static void loadWithRetry() {
        long delay = RETRY_INITIAL_MS;
        int attempt = 0;
        while (!loaded) {
            attempt++;
            if (loadOnce()) {
                return;
            }
            HookLog.w("module options not loaded yet (attempt=" + attempt
                    + "), retry in " + delay + "ms");
            try {
                Thread.sleep(delay);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            delay = Math.min(delay * 2, RETRY_MAX_MS);
        }
    }

    /** One-shot provider read used when the user unlocks while the retry loop sleeps. */
    private static void requestLoad() {
        if (loaded) {
            return;
        }
        Thread loader = new Thread(HyperVolumeAncSettings::loadOnce,
                "hypervolumeanc-options-refresh");
        loader.setDaemon(true);
        loader.start();
    }

    /** @return true once the options are authoritative (read applied or already loaded). */
    private static boolean loadOnce() {
        synchronized (LOAD_LOCK) {
            if (loaded) {
                return true;
            }
            Context context = appContext;
            if (context == null) {
                return false;
            }
            int startRevision = revision;
            Bundle result;
            try {
                result = context.getContentResolver().call(CONFIG_URI, METHOD_GET, null, null);
            } catch (Throwable error) {
                HookLog.w("failed to read module options", error);
                return false;
            }
            if (result == null) {
                HookLog.w("module options provider returned no result");
                return false;
            }
            boolean nextEnabled = result.getBoolean(EXTRA_MODULE_ENABLED, true);
            boolean nextIncludeOff = result.getBoolean(EXTRA_CYCLE_INCLUDE_OFF, false);
            boolean nextIsland = result.getBoolean(EXTRA_ISLAND_NOTIFICATION, true);
            boolean nextAppVolume = result.getBoolean(EXTRA_APP_VOLUME_ENTRY, true);

            boolean changed;
            synchronized (LOCK) {
                if (revision != startRevision) {
                    // 等待结果期间广播带来了更新的值，丢弃这份旧快照。
                    loaded = true;
                    return true;
                }
                changed = !loaded || moduleEnabled != nextEnabled
                        || cycleIncludeOff != nextIncludeOff
                        || islandNotification != nextIsland
                        || appVolumeEntry != nextAppVolume;
                moduleEnabled = nextEnabled;
                cycleIncludeOff = nextIncludeOff;
                islandNotification = nextIsland;
                appVolumeEntry = nextAppVolume;
                loaded = true;
                revision = startRevision + 1;
            }
            persistCache(nextEnabled, nextIncludeOff, nextIsland, nextAppVolume);
            HookLog.i("module options loaded enabled=" + nextEnabled
                    + " includeOff=" + nextIncludeOff
                    + " island=" + nextIsland
                    + " appVolume=" + nextAppVolume);
            HookDiagnostics.ok("hook_options", "模块选项",
                    "已同步 · 循环包含关闭=" + (nextIncludeOff ? "是" : "否"));
            if (changed) {
                notifyChanged();
            }
            return true;
        }
    }

    // ------------------------------------------------------------ 本地缓存

    private static SharedPreferences cache() {
        Context context = appContext;
        return context == null
                ? null
                : context.getSharedPreferences(CACHE_PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** 进程刚启动时先用上一次的值，不用等设置页进程被拉起。 */
    private static void seedFromCache() {
        try {
            SharedPreferences prefs = cache();
            if (prefs == null) {
                return;
            }
            if (!prefs.contains(CACHE_KEY_CYCLE_INCLUDE_OFF)
                    && !prefs.contains(CACHE_KEY_MODULE_ENABLED)) {
                return;
            }
            moduleEnabled = prefs.getBoolean(CACHE_KEY_MODULE_ENABLED, true);
            cycleIncludeOff = prefs.getBoolean(CACHE_KEY_CYCLE_INCLUDE_OFF, false);
            islandNotification = prefs.getBoolean(CACHE_KEY_ISLAND_NOTIFICATION, true);
            appVolumeEntry = prefs.getBoolean(CACHE_KEY_APP_VOLUME_ENTRY, true);
            HookLog.i("module options seeded from cache enabled=" + moduleEnabled
                    + " includeOff=" + cycleIncludeOff
                    + " island=" + islandNotification
                    + " appVolume=" + appVolumeEntry);
            HookDiagnostics.waiting("hook_options", "模块选项",
                    "先用本机缓存 · 循环包含关闭=" + (cycleIncludeOff ? "是" : "否")
                            + " · 等待设置同步");
        } catch (Throwable error) {
            HookLog.w("failed to read cached module options", error);
        }
    }

    private static void persistCache(boolean enabled, boolean includeOff,
                                     boolean island, boolean appVolume) {
        try {
            SharedPreferences prefs = cache();
            if (prefs == null) {
                return;
            }
            prefs.edit()
                    .putBoolean(CACHE_KEY_MODULE_ENABLED, enabled)
                    .putBoolean(CACHE_KEY_CYCLE_INCLUDE_OFF, includeOff)
                    .putBoolean(CACHE_KEY_ISLAND_NOTIFICATION, island)
                    .putBoolean(CACHE_KEY_APP_VOLUME_ENTRY, appVolume)
                    .apply();
        } catch (Throwable error) {
            HookLog.w("failed to cache module options", error);
        }
    }

    // ------------------------------------------------------------ 广播同步

    private static void registerReceiver() {
        if (observing) {
            return;
        }
        Context context = appContext;
        if (context == null) {
            return;
        }
        try {
            IntentFilter filter = new IntentFilter(ACTION_CONFIG_CHANGED);
            // 重启后首次读取可能发生在解锁之前（此时设置页进程不可用），
            // 解锁后再补读一次，免得一直停留在缓存值或默认值上。
            filter.addAction(Intent.ACTION_USER_UNLOCKED);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            context.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context receiverContext, Intent intent) {
                    String action = intent == null ? null : intent.getAction();
                    if (Intent.ACTION_USER_UNLOCKED.equals(action)
                            || Intent.ACTION_USER_PRESENT.equals(action)) {
                        if (!loaded) {
                            HookLog.i("user unlocked; re-reading module options");
                            requestLoad();
                        }
                        return;
                    }
                    if (!ACTION_CONFIG_CHANGED.equals(action)) {
                        return;
                    }
                    applyBroadcast(intent);
                }
            }, filter, Context.RECEIVER_EXPORTED);
            observing = true;
        } catch (Throwable error) {
            HookLog.w("failed to observe module options", error);
        }
    }

    private static void applyBroadcast(Intent intent) {
        boolean changed;
        boolean nextEnabled;
        boolean nextIncludeOff;
        boolean nextIsland;
        boolean nextAppVolume;
        synchronized (LOCK) {
            nextEnabled = intent.getBooleanExtra(EXTRA_MODULE_ENABLED, moduleEnabled);
            nextIncludeOff = intent.getBooleanExtra(EXTRA_CYCLE_INCLUDE_OFF, cycleIncludeOff);
            nextIsland = intent.getBooleanExtra(EXTRA_ISLAND_NOTIFICATION, islandNotification);
            nextAppVolume = intent.getBooleanExtra(EXTRA_APP_VOLUME_ENTRY, appVolumeEntry);
            changed = !loaded || moduleEnabled != nextEnabled
                    || cycleIncludeOff != nextIncludeOff
                    || islandNotification != nextIsland
                    || appVolumeEntry != nextAppVolume;
            moduleEnabled = nextEnabled;
            cycleIncludeOff = nextIncludeOff;
            islandNotification = nextIsland;
            appVolumeEntry = nextAppVolume;
            loaded = true;
            revision++;
        }
        persistCache(nextEnabled, nextIncludeOff, nextIsland, nextAppVolume);
        HookLog.i("module options changed enabled=" + nextEnabled
                + " includeOff=" + nextIncludeOff
                + " island=" + nextIsland
                + " appVolume=" + nextAppVolume);
        HookDiagnostics.ok("hook_options", "模块选项",
                "设置页已更新 · 循环包含关闭=" + (nextIncludeOff ? "是" : "否"));
        if (changed) {
            notifyChanged();
        }
    }

    private static void notifyChanged() {
        Runnable listener = changeListener;
        if (listener != null) {
            listener.run();
        }
    }
}
