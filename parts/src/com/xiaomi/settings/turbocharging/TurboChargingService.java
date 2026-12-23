/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.turbocharging;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import androidx.preference.PreferenceManager;

import com.android.internal.os.BackgroundThread;
import com.xiaomi.settings.R;
import com.xiaomi.settings.utils.FileUtils;

/**
 * Turbo charging: raises the battery charge current limit while the battery is cool, and
 * lowers it to hold the battery at the selected temperature limit.
 *
 * mi_thermald caps charging by writing battery/constant_charge_current from a PID loop on
 * the board temperature. It knows nothing about the user's limit and lets the phone settle
 * around 44-45 degrees C, so leaving it in charge above the limit is not enough. While the
 * battery is charging, every poll picks a current from the thermal daemon's own limit and:
 *  - a floor, which is the selected current, tapered to nothing over the last TAPER_RANGE
 *    before the temperature limit;
 *  - a ceiling, which exists once the limit is reached. It steps down to MIN_CEILING while
 *    the battery is at the limit and slowly back up once it has cooled by HYSTERESIS.
 * The ceiling only ever lowers the current, so a lower thermal daemon limit always wins at
 * the temperature limit. It is kept until the charger is unplugged, since heavy use can make
 * the battery stop charging for a moment while it is still hot. When charging stops or turbo
 * charging is turned off, the limit the thermal daemon last set is written back. The ADSP's
 * own JEITA protection is not affected.
 *
 * The temperature is read from sysfs, because BatteryService only broadcasts temperature
 * changes of a full degree. Polling runs on a background thread, since every poll does sysfs
 * I/O, and holds a wake lock: suspend would freeze both this loop and mi_thermald while the
 * battery keeps charging at whatever limit was set last.
 */
public class TurboChargingService extends Service
        implements SharedPreferences.OnSharedPreferenceChangeListener {
    private static final String TAG = "XiaomiPartsTurboCharging";

    static final String PREF_ENABLED = "turbo_enabled";
    static final String PREF_CURRENT = "turbo_current";
    static final String PREF_TEMP_LIMIT = "turbo_temp_limit";
    static final String PREF_SPORT_MODE = "turbo_sport_mode";

    static final String FCC_NODE = "/sys/class/power_supply/battery/constant_charge_current";
    static final String TEMP_NODE = "/sys/class/power_supply/battery/temp";
    private static final String SPORT_MODE_NODE = "/sys/class/qcom-battery/sport_mode";

    // mi_thermald re-evaluates every 2 s; poll faster so our limit wins most of the time.
    private static final long POLL_INTERVAL_MS = 1000;

    // Temperatures are tenths of a degree C, currents are uA.
    private static final int TAPER_RANGE = 30;
    private static final int HYSTERESIS = 10;
    // The taper moves in steps, and only back up once the battery has cooled a bit further, so
    // that sensor noise does not cause constant writes.
    private static final long TAPER_STEP = 500_000;
    private static final int TAPER_HYSTERESIS = 5;
    // Keeps our limits off the round values that mi_thermald uses, or a limit set by it could
    // not be told apart from our own.
    private static final long LIMIT_OFFSET = 25_000;
    // Just under the lowest limit in the stock thermal-normal.conf (600 mA).
    private static final long MIN_CEILING = 600_000 - LIMIT_OFFSET;
    private static final long NO_CEILING = Long.MAX_VALUE;
    // Lower the ceiling on every poll, but raise it slowly: the battery cools slowly too.
    private static final long CEILING_STEP_DOWN = 1_000_000;
    private static final long CEILING_STEP_UP = 250_000;
    private static final long CEILING_STEP_UP_INTERVAL_MS = 5000;

    /** Whether the temperature limit is holding the current down. Set by the poll thread. */
    static volatile boolean sLimiting;

    // Serialize shutdown and recovery even if Android immediately recreates this service.
    private final Handler mPollHandler = new Handler(BackgroundThread.get().getLooper());
    // Boot-scoped rollback data is written on the polling thread before changing sysfs.
    private SharedPreferences mRollback;
    private int mBootCount;
    private SharedPreferences mPrefs;

    private boolean mPlugged;
    private boolean mCharging;
    // Whether turbo charging is enabled with a charger connected, even if not charging.
    private boolean mSessionActive;
    private boolean mPolling;
    // Bumped on every start/stop so a poll already in flight cannot keep the loop alive.
    private volatile int mPollGeneration;

    // Only used on the polling thread.
    private PowerManager.WakeLock mWakeLock;
    private long mCeiling = NO_CEILING;
    private long mCeilingRaisedAt;
    // The last tapered floor. Starts high, so that the first poll takes the value as it is.
    private long mTaperedFloor = Long.MAX_VALUE;
    private boolean mSportModeSet;

    private final BroadcastReceiver mBatteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            mPlugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
            mCharging = isCharging(intent);
            update();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mRollback = getSharedPreferences("charge_current_rollback", MODE_PRIVATE);
        mBootCount = Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        mWakeLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG);
        mWakeLock.setReferenceCounted(false);
        mPollHandler.post(() -> {
            // The node may still be set from a previous run of this service that was killed
            // without cleaning up, so start from a known state.
            FileUtils.writeLine(SPORT_MODE_NODE, "0");
            restoreWhenIdle(0);
        });

        mPrefs = PreferenceManager.getDefaultSharedPreferences(this);
        mPrefs.registerOnSharedPreferenceChangeListener(this);
        registerReceiver(mBatteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                Context.RECEIVER_NOT_EXPORTED);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        // Invalidate delayed polls and retry callbacks belonging to this instance.
        ++mPollGeneration;
        mPollHandler.removeCallbacksAndMessages(null);
        mPollHandler.post(this::release);
        unregisterReceiver(mBatteryReceiver);
        mPrefs.unregisterOnSharedPreferenceChangeListener(this);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
        if (key != null && key.startsWith("turbo_")) {
            update();
        }
    }

    /** Whether the battery is charging and not yet full, from ACTION_BATTERY_CHANGED. */
    static boolean isCharging(Intent battery) {
        return battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                && battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                        == BatteryManager.BATTERY_STATUS_CHARGING
                && battery.getIntExtra(BatteryManager.EXTRA_LEVEL, 0)
                        < battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
    }

    static boolean isEnabled(SharedPreferences prefs) {
        return prefs.getBoolean(PREF_ENABLED, false);
    }

    static long getFloor(Context context, SharedPreferences prefs) {
        return Long.parseLong(prefs.getString(PREF_CURRENT,
                context.getString(R.string.turbo_current_default)));
    }

    static int getTempLimit(Context context, SharedPreferences prefs) {
        return Integer.parseInt(prefs.getString(PREF_TEMP_LIMIT,
                context.getString(R.string.turbo_temp_default)));
    }

    private void update() {
        boolean sessionActive = isEnabled(mPrefs) && mPlugged;
        if (sessionActive && mCharging) {
            startPolling();
        } else {
            stopPolling();
        }
        if (mSessionActive && !sessionActive) {
            mPollHandler.post(this::forgetTemperatureState);
        }
        mSessionActive = sessionActive;
    }

    private void forgetTemperatureState() {
        mCeiling = NO_CEILING;
        mTaperedFloor = Long.MAX_VALUE;
    }

    private void updateCurrentLimit() {
        long current = FileUtils.readLong(FCC_NODE, -1);
        if (current < 0 || mBootCount < 0) return;

        // A temperature that can't be read counts as too hot.
        long temp = FileUtils.readLong(TEMP_NODE, Long.MAX_VALUE);
        int tempLimit = getTempLimit(this, mPrefs);
        long floor = getFloor(this, mPrefs);

        // The limit to go back to: what the thermal daemon set last.
        boolean owned = ownsCurrent(current);
        long baseline = owned ? mRollback.getLong("baseline", current) : current;

        updateTaperedFloor(floor, temp, tempLimit);
        long target = Math.max(baseline, mTaperedFloor);
        updateCeiling(temp, tempLimit, Math.min(current, floor), target);
        target = Math.min(target, mCeiling);

        if (target != baseline) {
            applyLimit(target, baseline, current, owned);
        } else if (owned) {
            restoreThermalLimit();
        } else if (mRollback.contains("boot")) {
            mRollback.edit().clear().commit();
        }
    }

    /** Follows the taper down right away, but up only as far as TAPER_HYSTERESIS allows. */
    private void updateTaperedFloor(long floor, long temp, int tempLimit) {
        long tapered = taperFloor(floor, temp, tempLimit);
        if (tapered > mTaperedFloor) {
            tapered = Math.max(mTaperedFloor,
                    taperFloor(floor, temp + TAPER_HYSTERESIS, tempLimit));
        }
        mTaperedFloor = tapered;
    }

    private static long taperFloor(long floor, long temp, int tempLimit) {
        if (temp >= tempLimit) return 0;
        long margin = tempLimit - temp;
        if (margin >= TAPER_RANGE) return floor;
        return Math.max(0, alignLimit(floor * margin / TAPER_RANGE));
    }

    /** Rounds a limit down to a step that mi_thermald does not use. */
    private static long alignLimit(long limit) {
        return limit / TAPER_STEP * TAPER_STEP - LIMIT_OFFSET;
    }

    /** Moves the ceiling. A new one starts from start; it is lifted when it reaches target. */
    private void updateCeiling(long temp, int tempLimit, long start, long target) {
        long now = SystemClock.uptimeMillis();
        if (temp >= tempLimit) {
            if (mCeiling == NO_CEILING) {
                Log.i(TAG, "Battery at " + temp + ", limiting current");
                mCeiling = alignLimit(start);
            }
            mCeiling = Math.max(MIN_CEILING, mCeiling - CEILING_STEP_DOWN);
            mCeilingRaisedAt = now;
        } else if (mCeiling != NO_CEILING && temp <= tempLimit - HYSTERESIS
                && now - mCeilingRaisedAt >= CEILING_STEP_UP_INTERVAL_MS) {
            mCeiling += CEILING_STEP_UP;
            mCeilingRaisedAt = now;
            if (mCeiling >= target) {
                Log.i(TAG, "Battery at " + temp + ", no longer limiting current");
                mCeiling = NO_CEILING;
            }
        }
        sLimiting = mCeiling != NO_CEILING;
    }

    private void applyLimit(long target, long baseline, long current, boolean owned) {
        boolean recorded = owned && mRollback.getLong("requested", -1) == target;
        if (recorded && current == target) return;

        // A pending write has no readback yet. If power management clamps the request,
        // keep retrying while preserving the original thermal limit.
        if (!recorded && !mRollback.edit().putInt("boot", mBootCount)
                .putLong("baseline", baseline).putLong("requested", target)
                .putLong("previous", current).remove("applied").commit()) {
            // Without a saved rollback, only allow changes in the safe direction.
            if (target > current) return;
        }
        if (FileUtils.writeLine(FCC_NODE, String.valueOf(target))) {
            long applied = FileUtils.readLong(FCC_NODE, -1);
            if (applied >= 0 && applied != mRollback.getLong("applied", -1)) {
                mRollback.edit().putLong("applied", applied).commit();
            }
        }
    }

    private boolean ownsCurrent(long current) {
        if (mBootCount < 0 || mRollback.getInt("boot", -1) != mBootCount) return false;
        long applied = mRollback.getLong("applied", -1);
        if (applied >= 0) return current == applied;
        // A process death can interrupt the write/readback pair. Either the write never
        // happened, or the charger may have clamped it on the way to the requested limit.
        if (current == mRollback.getLong("previous", -1)) return true;
        long baseline = mRollback.getLong("baseline", current);
        long requested = mRollback.getLong("requested", baseline);
        return current >= Math.min(baseline, requested)
                && current <= Math.max(baseline, requested);
    }

    private boolean restoreThermalLimit() {
        if (!mRollback.contains("boot")) return true;
        if (mBootCount < 0) return false;
        if (mRollback.getInt("boot", -1) == mBootCount) {
            long current = FileUtils.readLong(FCC_NODE, -1);
            if (current < 0) return false;
            long baseline = mRollback.getLong("baseline", current);
            if (current != baseline && ownsCurrent(current)) {
                Log.i(TAG, "Restoring thermal limit " + baseline);
                if (!FileUtils.writeLine(FCC_NODE, String.valueOf(baseline))) return false;
                long restored = FileUtils.readLong(FCC_NODE, -1);
                if (restored < 0 || restored > baseline) return false;
            }
        }
        return mRollback.edit().clear().commit();
    }

    private void restoreWhenIdle(int generation) {
        if (generation == mPollGeneration && !release()) {
            mPollHandler.postDelayed(() -> restoreWhenIdle(generation), POLL_INTERVAL_MS);
        }
    }

    /** Hands the charger back to the thermal daemon. Returns false if that needs a retry. */
    private boolean release() {
        sLimiting = false;
        boolean released = setSportMode(false) & restoreThermalLimit();
        // Released even if a write failed, so that a broken node can't block suspend.
        mWakeLock.release();
        return released;
    }

    private void startPolling() {
        if (mPolling) return;
        Log.i(TAG, "Charging, managing the current limit");
        mPolling = true;
        final int generation = ++mPollGeneration;
        mPollHandler.post(() -> poll(generation));
    }

    private void poll(int generation) {
        if (generation != mPollGeneration) return;
        if (!mWakeLock.isHeld()) mWakeLock.acquire();
        updateCurrentLimit();
        setSportMode(!sLimiting && mPrefs.getBoolean(PREF_SPORT_MODE, false));
        mPollHandler.postDelayed(() -> poll(generation), POLL_INTERVAL_MS);
    }

    private void stopPolling() {
        if (!mPolling) return;
        Log.i(TAG, "Stopped managing the current limit");
        mPolling = false;
        final int generation = ++mPollGeneration;
        mPollHandler.post(() -> restoreWhenIdle(generation));
    }

    /** Returns whether the node is known to be in the wanted state. */
    private boolean setSportMode(boolean enabled) {
        if (enabled != mSportModeSet
                && FileUtils.writeLine(SPORT_MODE_NODE, enabled ? "1" : "0")) {
            mSportModeSet = enabled;
        }
        return enabled == mSportModeSet;
    }
}
