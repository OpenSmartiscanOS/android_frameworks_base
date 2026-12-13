/*
 * Copyright (C) 2026 The Smartiscan Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.smartiscan;

import android.util.Slog;

/**
 * Smartiscan L1 hook points inside system_server (HOOKS.md). Every hook takes primitive arguments only and
 * does nothing until the Smartiscan shell (frameworks/smartiscan, smartiscan-service) installs a listener at
 * boot; without the shell the system behaves as stock A16.
 */
public final class SmartiscanServerHooks {
    private static final String TAG = "SmartiscanServerHooks";

    private SmartiscanServerHooks() {}

    /** Wallpaper hook: a static wallpaper image was set and written (A11 WallpaperManagerServiceSmtEx). */
    public interface WallpaperListener {
        /**
         * Called from WallpaperManagerService with its lock held: must not block and must not call back into
         * WallpaperManagerService (post the work).
         *
         * @param which WallpaperManager.FLAG_SYSTEM / FLAG_LOCK bits of the set
         */
        void onStaticWallpaperSet(int callingUid, String callingPackage, int which, int userId);
    }

    private static volatile WallpaperListener sWallpaperListener;

    public static void setWallpaperListener(WallpaperListener listener) {
        sWallpaperListener = listener;
    }

    /** WallpaperManagerService.notifyWallpaperChanged for an image set through setWallpaper. */
    public static void onStaticWallpaperSet(int callingUid, String callingPackage, int which, int userId) {
        WallpaperListener l = sWallpaperListener;
        if (l == null) return;
        try {
            l.onStaticWallpaperSet(callingUid, callingPackage, which, userId);
        } catch (RuntimeException e) {
            Slog.w(TAG, "wallpaper listener failed", e);
        }
    }

    /**
     * Keyguard pin hook (KeyguardSmartisan-12 "pin to the lockscreen", A11 KeyguardControllerSmtEx /
     * ActivityStackViewController overlap-keyguard): lets one task stay visible and running while the
     * keyguard shows, without occluding it. The policy lives in the shell; WM only asks it.
     */
    public interface KeyguardOverlapPolicy {
        /** Lock-free; WM calls it with its global lock held. True while a task is registered. */
        boolean isActive();

        /**
         * Lock-free. True when the activity (task, root task, uid, root task windowing mode) may show over
         * the keyguard.
         */
        boolean canShowOverKeyguard(int taskId, int rootTaskId, int uid, int windowingMode);
    }

    private static volatile KeyguardOverlapPolicy sKeyguardOverlapPolicy;
    private static volatile Runnable sKeyguardOverlapUpdater;

    public static void setKeyguardOverlapPolicy(KeyguardOverlapPolicy policy) {
        sKeyguardOverlapPolicy = policy;
    }

    /** Installed by WM (KeyguardController): re-evaluates keyguard visibility asynchronously. */
    public static void setKeyguardOverlapUpdater(Runnable updater) {
        sKeyguardOverlapUpdater = updater;
    }

    /** The shell changed the registration; WM re-evaluates on its own thread. */
    public static void requestKeyguardOverlapUpdate() {
        Runnable r = sKeyguardOverlapUpdater;
        if (r != null) r.run();
    }

    public static boolean isKeyguardOverlapActive() {
        KeyguardOverlapPolicy p = sKeyguardOverlapPolicy;
        try {
            return p != null && p.isActive();
        } catch (RuntimeException e) {
            Slog.w(TAG, "keyguard overlap policy failed", e);
            return false;
        }
    }

    public static boolean canShowOverKeyguard(int taskId, int rootTaskId, int uid, int windowingMode) {
        KeyguardOverlapPolicy p = sKeyguardOverlapPolicy;
        try {
            return p != null && p.isActive() && p.canShowOverKeyguard(taskId, rootTaskId, uid, windowingMode);
        } catch (RuntimeException e) {
            Slog.w(TAG, "keyguard overlap policy failed", e);
            return false;
        }
    }
}
