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
import android.provider.Settings;
import android.util.Log;

import androidx.preference.PreferenceManager;

import com.android.internal.os.BackgroundThread;
import com.xiaomi.settings.R;
import com.xiaomi.settings.utils.FileUtils;

/**
 * Turbo charging: keeps the battery charge current limit at or above a floor.
 *
 * mi_thermald caps charging by writing battery/constant_charge_current from a PID loop on
 * the board temperature. While a charger is connected and turbo charging is on, this
 * service polls the limit and raises it back to the floor whenever the thermal daemon
 * set it lower. When the battery reaches the cutoff temperature, or the floor stops being
 * enforced, it writes back the limit the thermal daemon last set and leaves it alone
 * until the battery cools by HYSTERESIS. The ADSP's own JEITA protection is not affected.
 *
 * Polling runs on a background thread, since every poll does sysfs I/O. It uses uptime-based
 * delays, so it pauses while the system is suspended; mi_thermald is frozen then too, so
 * the limit cannot be lowered behind our back until both resume.
 */
public class TurboChargingService extends Service
        implements SharedPreferences.OnSharedPreferenceChangeListener {
    private static final String TAG = "XiaomiPartsTurboCharging";

    static final String PREF_ENABLED = "turbo_enabled";
    static final String PREF_CURRENT = "turbo_current";
    static final String PREF_TEMP_LIMIT = "turbo_temp_limit";
    static final String PREF_SPORT_MODE = "turbo_sport_mode";

    static final String FCC_NODE = "/sys/class/power_supply/battery/constant_charge_current";
    private static final String SPORT_MODE_NODE = "/sys/class/qcom-battery/sport_mode";

    // mi_thermald re-evaluates every 2 s; poll faster so the floor wins most of the time.
    private static final long POLL_INTERVAL_MS = 1000;
    // Resume 2 degrees C below the cutoff (values are tenths of a degree).
    static final int HYSTERESIS = 20;

    /** Updated by battery and preference callbacks on the main thread. */
    static volatile boolean sHot;

    // Serialize shutdown and recovery even if Android immediately recreates this service.
    private final Handler mPollHandler = new Handler(BackgroundThread.get().getLooper());
    // Boot-scoped rollback data is written on the polling thread before changing sysfs.
    private SharedPreferences mRollback;
    private int mBootCount;
    private SharedPreferences mPrefs;

    private boolean mPlugged;
    private int mTemperature;
    private boolean mPolling;
    // Bumped on every start/stop so a poll already in flight cannot keep the loop alive.
    private volatile int mPollGeneration;
    private boolean mSportModeSet;

    private final BroadcastReceiver mBatteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            mPlugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
            mTemperature = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
            update();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mRollback = getSharedPreferences("charge_current_rollback", MODE_PRIVATE);
        mBootCount = Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        mPollHandler.post(() -> restoreWhenIdle(0));

        // The node may still be set from a previous run of this service that was killed
        // without cleaning up, so start from a known state.
        FileUtils.writeLine(SPORT_MODE_NODE, "0");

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
        mPollHandler.post(this::restoreThermalLimit);
        setSportMode(false);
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
        boolean active = isEnabled(mPrefs) && mPlugged;
        if (active) {
            updateHot();
        } else {
            sHot = false;
        }
        boolean enforce = active && !sHot;
        if (enforce) {
            startPolling();
        } else {
            stopPolling();
        }
        setSportMode(enforce && mPrefs.getBoolean(PREF_SPORT_MODE, false));
    }

    private void updateHot() {
        int limit = getTempLimit(this, mPrefs);
        if (mTemperature >= limit) {
            if (!sHot) Log.i(TAG, "Battery at " + mTemperature + ", pausing");
            sHot = true;
        } else if (sHot && mTemperature <= limit - HYSTERESIS) {
            Log.i(TAG, "Battery at " + mTemperature + ", resuming");
            sHot = false;
        }
    }

    private void enforceFloor() {
        long floor = getFloor(this, mPrefs);
        long current = FileUtils.readLong(FCC_NODE, -1);
        if (current < 0 || mBootCount < 0) return;

        boolean owned = ownsCurrent(current);
        if (owned && floor != mRollback.getLong("floor", -1)) {
            // First release the old override. Its rollback stays valid even if the
            // process dies before the new floor is applied on the next poll.
            restoreThermalLimit();
            return;
        }
        if (current >= floor) {
            if (!owned && mRollback.contains("boot")) mRollback.edit().clear().commit();
            return;
        }

        long baseline = owned ? mRollback.getLong("baseline", current) : current;
        // A pending write has no readback yet. If power management clamps the floor,
        // keep retrying while preserving the original thermal limit.
        if (!owned && !mRollback.edit().putInt("boot", mBootCount)
                .putLong("baseline", baseline).putLong("floor", floor)
                .remove("applied").commit()) return;
        if (FileUtils.writeLine(FCC_NODE, String.valueOf(floor))) {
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
        // A process death can interrupt the write/readback pair. The charger can clamp
        // the requested floor; only consider a rollback that lowers the present limit.
        return current > mRollback.getLong("baseline", current)
                && current <= mRollback.getLong("floor", -1);
    }

    private boolean restoreThermalLimit() {
        if (!mRollback.contains("boot")) return true;
        if (mBootCount < 0) return false;
        if (mRollback.getInt("boot", -1) == mBootCount) {
            long current = FileUtils.readLong(FCC_NODE, -1);
            if (current < 0) return false;
            long baseline = mRollback.getLong("baseline", current);
            if (current > baseline && ownsCurrent(current)) {
                Log.i(TAG, "Restoring thermal limit " + baseline);
                if (!FileUtils.writeLine(FCC_NODE, String.valueOf(baseline))) return false;
                long restored = FileUtils.readLong(FCC_NODE, -1);
                if (restored < 0 || restored > baseline) return false;
            }
        }
        return mRollback.edit().clear().commit();
    }

    private void restoreWhenIdle(int generation) {
        if (generation == mPollGeneration && !restoreThermalLimit()) {
            mPollHandler.postDelayed(() -> restoreWhenIdle(generation), POLL_INTERVAL_MS);
        }
    }

    private void startPolling() {
        if (mPolling) return;
        Log.i(TAG, "Charger connected, enforcing floor");
        mPolling = true;
        final int generation = ++mPollGeneration;
        mPollHandler.post(() -> poll(generation));
    }

    private void poll(int generation) {
        if (generation != mPollGeneration || sHot) return;
        enforceFloor();
        mPollHandler.postDelayed(() -> poll(generation), POLL_INTERVAL_MS);
    }

    private void stopPolling() {
        if (!mPolling) return;
        Log.i(TAG, "Stopped enforcing floor");
        mPolling = false;
        final int generation = ++mPollGeneration;
        mPollHandler.post(() -> restoreWhenIdle(generation));
    }

    private void setSportMode(boolean enabled) {
        if (enabled == mSportModeSet) return;
        if (FileUtils.writeLine(SPORT_MODE_NODE, enabled ? "1" : "0")) {
            mSportModeSet = enabled;
        }
    }
}
