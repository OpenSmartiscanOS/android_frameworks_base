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
}
