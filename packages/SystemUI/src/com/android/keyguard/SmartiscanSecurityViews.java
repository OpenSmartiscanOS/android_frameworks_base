/*
 * Smartiscan P1.4: which unlock pages are A11 pages, and building them.
 */
package com.android.keyguard;

import android.content.Context;

import com.android.keyguard.KeyguardSecurityModel.SecurityMode;

import org.smartiscan.systemui.KeyguardSecurityStyle;
import org.smartiscan.systemui.adapter.KeyguardCache;

final class SmartiscanSecurityViews {
    private SmartiscanSecurityViews() {}

    /** Lineage pattern size of the current user, refreshed when a pattern page is requested. */
    static byte sPatternSize = 3;

    private static KeyguardSecurityStyle style() {
        return KeyguardCache.INSTANCE.getState().getValue().getSecurity();
    }

    /** The A11 lockscreen is active and has the art for [mode]. Main thread, memory only. */
    static boolean handles(SecurityMode mode) {
        KeyguardSecurityStyle style = style();
        if (style == null || !KeyguardCache.INSTANCE.getState().getValue().getActive()) return false;
        if (mode == SecurityMode.PIN) return true;
        if (mode == SecurityMode.Password) return style.getPasswordReady();
        if (mode == SecurityMode.SimPin || mode == SecurityMode.SimPuk) return style.getSimReady();
        // A11 has only the 3 x 3 pattern; other Lineage sizes keep the native page.
        if (mode == SecurityMode.Pattern) return style.getPatternReady() && sPatternSize == 3;
        return false;
    }

    static boolean isSmartiscan(KeyguardInputViewController<?> controller) {
        return controller instanceof SmartiscanPinViewController
                || controller instanceof SmartiscanPatternViewController
                || controller instanceof SmartiscanPasswordViewController
                || controller instanceof SmartiscanSimViewController;
    }

    /** A cached A11 page still uses the current theme style. */
    static boolean isCurrent(KeyguardInputViewController<?> controller) {
        if (controller instanceof SmartiscanPinViewController) {
            return ((SmartiscanPinViewController) controller).style() == style();
        }
        if (controller instanceof SmartiscanPatternViewController) {
            return ((SmartiscanPatternViewController) controller).style() == style();
        }
        if (controller instanceof SmartiscanPasswordViewController) {
            return ((SmartiscanPasswordViewController) controller).style() == style();
        }
        if (controller instanceof SmartiscanSimViewController) {
            return ((SmartiscanSimViewController) controller).style() == style();
        }
        return true;
    }

    /**
     * A11 snapToTopDismiss: on success the unlock page and the whole lockscreen slide up off the screen in
     * 300 ms (Scroller default ViscousFluid), then the keyguard finishes ([end]).
     */
    static boolean slideOutOnSuccess(android.view.View page, Runnable end) {
        android.view.View container = page;
        while (container != null && !(container instanceof KeyguardSecurityContainer)) {
            container = container.getParent() instanceof android.view.View
                    ? (android.view.View) container.getParent() : null;
        }
        if (container == null) return false;
        float distance = container.getHeight() + 200f
                * org.smartiscan.ui.Design.scale(page.getContext());
        org.smartiscan.systemui.adapter.SmartiscanKeyguardTouch.slideOut(300L);
        container.animate().translationY(-distance).setDuration(300L)
                .setInterpolator(org.smartiscan.systemui.ViscousFluidInterpolator.INSTANCE)
                .withEndAction(end).start();
        return true;
    }

    static KeyguardInputView create(SecurityMode mode, Context context) {
        if (!handles(mode)) return null;
        if (mode == SecurityMode.Pattern) return new SmartiscanPatternView(context, style());
        if (mode == SecurityMode.Password) return new SmartiscanPasswordView(context, style());
        if (mode == SecurityMode.SimPin || mode == SecurityMode.SimPuk) {
            return new SmartiscanSimView(context, style(), mode == SecurityMode.SimPuk);
        }
        return new SmartiscanPinView(context, style());
    }
}
