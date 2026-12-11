/*
 * Smartiscan P1.4: A11 fingerprint feedback on the unlock pages (handleFingerprintFailed /
 * handleFingerprintLockOut). Authentication itself is native.
 */
package com.android.keyguard;

import android.hardware.biometrics.BiometricSourceType;
import android.hardware.fingerprint.FingerprintManager;

final class SmartiscanFingerprintTips extends KeyguardUpdateMonitorCallback {
    interface Page {
        /** Red [text] with the A11 tip shake. */
        void showFingerprintTip(CharSequence text);
    }

    private final KeyguardUpdateMonitor mMonitor;
    private final Page mPage;
    private final boolean mPattern;

    SmartiscanFingerprintTips(KeyguardUpdateMonitor monitor, Page page, boolean pattern) {
        mMonitor = monitor;
        mPage = page;
        mPattern = pattern;
    }

    void attach() {
        mMonitor.registerCallback(this);
    }

    void detach() {
        mMonitor.removeCallback(this);
    }

    @Override
    public void onBiometricAuthFailed(BiometricSourceType type) {
        // A11: under-display fingerprint devices leave the text alone (the sensor UI reacts).
        if (type != BiometricSourceType.FINGERPRINT || mMonitor.isUdfpsSupported()) return;
        mPage.showFingerprintTip(res().getString(org.smartiscan.systemui.R.string.smartiscan_kg_fp_again));
    }

    @Override
    public void onBiometricError(int msgId, String errString, BiometricSourceType type) {
        if (type != BiometricSourceType.FINGERPRINT) return;
        if (msgId == FingerprintManager.FINGERPRINT_ERROR_LOCKOUT
                || msgId == FingerprintManager.FINGERPRINT_ERROR_LOCKOUT_PERMANENT) {
            mPage.showFingerprintTip(res().getString(mPattern
                    ? org.smartiscan.systemui.R.string.smartiscan_kg_fp_lockout_pattern
                    : org.smartiscan.systemui.R.string.smartiscan_kg_fp_lockout_password));
        }
    }

    private android.content.res.Resources mResources;

    SmartiscanFingerprintTips withResources(android.content.res.Resources resources) {
        mResources = resources;
        return this;
    }

    private android.content.res.Resources res() {
        return mResources;
    }
}
