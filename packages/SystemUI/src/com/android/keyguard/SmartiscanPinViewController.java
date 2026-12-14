/*
 * Smartiscan P1.4: controller of the A11 easy password page. Verification, failure reporting and lockout are the
 * native KeyguardAbsKeyInputViewController code; this class only feeds digits and shows A11 texts.
 */
package com.android.keyguard;

import android.content.res.ColorStateList;
import android.os.CountDownTimer;
import android.os.SystemClock;

import com.android.internal.util.LatencyTracker;
import com.android.internal.widget.LockPatternUtils;
import com.android.keyguard.KeyguardSecurityModel.SecurityMode;
import com.android.systemui.bouncer.ui.helper.BouncerHapticPlayer;
import com.android.systemui.classifier.FalsingCollector;
import com.android.systemui.flags.FeatureFlags;
import com.android.systemui.user.domain.interactor.SelectedUserInteractor;
import com.android.systemui.util.wrapper.LockPatternCheckerWrapper;

import org.smartiscan.systemui.KeyguardPinPad;
import org.smartiscan.systemui.R;

public class SmartiscanPinViewController
        extends KeyguardAbsKeyInputViewController<SmartiscanPinView> {
    /** A16 minimum PIN length: the confirm key appears from 4 digits. */
    private static final int CONFIRM_FROM = 4;
    private final KeyguardUpdateMonitor mUpdateMonitor;
    private final FalsingCollector mFalsing;
    private CountDownTimer mA11Countdown;
    private SmartiscanFingerprintTips mFingerprintTips;
    private boolean mShowingError;

    private final KeyguardPinPad.Listener mListener = new KeyguardPinPad.Listener() {
        @Override
        public void onDigit(int digit) {
            if (!mView.appendDigit(digit)) return;
            onUserInput();
            int auto = autoSubmitLength();
            if (auto > 0 && mView.getLength() == auto) verifyPasswordAndUnlock();
        }

        @Override
        public void onDelete() {
            mView.deleteDigit();
            onUserInput();
        }

        @Override
        public void onConfirm() {
            verifyPasswordAndUnlock();
        }

        @Override
        public void onCancel() {
            // A11 dismiss(false): back to the main lockscreen page.
            getKeyguardSecurityCallback().onCancelClicked();
        }

        @Override
        public void onKeyDown() {
            // As the native NumPadKey: key taps are not false touches.
            mFalsing.avoidGesture();
            mView.doHapticKeyClick();
        }
    };

    protected SmartiscanPinViewController(SmartiscanPinView view,
            KeyguardUpdateMonitor keyguardUpdateMonitor,
            SecurityMode securityMode,
            LockPatternUtils lockPatternUtils,
            KeyguardSecurityCallback keyguardSecurityCallback,
            KeyguardMessageAreaController.Factory messageAreaControllerFactory,
            LatencyTracker latencyTracker, FalsingCollector falsingCollector,
            EmergencyButtonController emergencyButtonController,
            FeatureFlags featureFlags, SelectedUserInteractor selectedUserInteractor,
            BouncerHapticPlayer bouncerHapticPlayer,
            UserActivityNotifier userActivityNotifier,
            LockPatternCheckerWrapper lockPatternCheckerWrapper) {
        super(view, keyguardUpdateMonitor, securityMode, lockPatternUtils, keyguardSecurityCallback,
                messageAreaControllerFactory, latencyTracker, falsingCollector,
                emergencyButtonController, featureFlags, selectedUserInteractor, bouncerHapticPlayer,
                userActivityNotifier, lockPatternCheckerWrapper);
        mUpdateMonitor = keyguardUpdateMonitor;
        mFalsing = falsingCollector;
    }

    /**
     * Digits after which the PIN is submitted without a confirm key. A11 (KeyguardSimplePasswordView,
     * getPasswordLengthSmartisan): a 4 or 6 digit PIN goes as soon as it is complete (user 2026-12-14: as A11).
     * A16 knows the length only once the PIN was verified since boot, or with its own auto confirm on
     * (at least 6 digits); until then the bottom right key confirms. Other lengths: native auto confirm only.
     */
    int autoSubmitLength() {
        int userId = mSelectedUserInteractor.getSelectedUserId();
        int length = mLockPatternUtils.getPinLength(userId);
        if (length == 4 || length == 6) return length;
        if (mLockPatternUtils.isAutoPinConfirmEnabled(userId)
                && length >= LockPatternUtils.MIN_AUTO_PIN_REQUIREMENT_LENGTH) {
            return length;
        }
        return -1;
    }

    @Override
    protected void onViewAttached() {
        super.onViewAttached();
        mView.mPad.setListener(mListener);
        mFingerprintTips = new SmartiscanFingerprintTips(mUpdateMonitor, text -> {
            if (mLockedOut) return;
            mView.mPad.setTip(text, true);
            mView.mPad.shakeTip();
        }, false).withResources(mView.getResources());
        mFingerprintTips.attach();
        resetState();
    }

    /** Dots and confirm key for the known PIN length (it becomes known after the first unlock since boot). */
    private void updateSubmitMode() {
        int auto = autoSubmitLength();
        mView.mPad.setDotCount(auto > 0 ? auto : 4);
        mView.mPad.setConfirmFrom(auto > 0 ? -1 : CONFIRM_FROM);
    }

    @Override
    protected void onViewDetached() {
        super.onViewDetached();
        mView.mPad.setListener(null);
        if (mFingerprintTips != null) mFingerprintTips.detach();
        mFingerprintTips = null;
    }

    @Override
    void resetState() {
        updateSubmitMode();
        mView.resetState();
        if (mLockedOut) return;
        showDefaultTip();
    }

    private void showDefaultTip() {
        mView.mPad.setTip(mView.getResources().getString(R.string.smartiscan_kg_enter_password), false);
        int userId = mSelectedUserInteractor.getSelectedUserId();
        mView.mPad.setRebootTip(mUpdateMonitor.isUserUnlocked(userId) ? null
                : mView.getResources().getString(R.string.smartiscan_kg_reboot_tip));
    }

    @Override
    protected int getInitialMessageResId() {
        return 0;
    }

    @Override
    protected void startErrorAnimation() {
        if (!mLockedOut) {
            mView.mPad.setTip(mView.getResources().getString(R.string.smartiscan_kg_wrong_password), true);
        }
        mShowingError = true;
        mView.mPad.playError(() -> {
            mShowingError = false;
            mView.resetPasswordText(false, false);
            if (mLockedOut) mView.mPad.setInputEnabled(false);
            return kotlin.Unit.INSTANCE;
        });
    }

    @Override
    protected void handleAttemptLockout(long elapsedRealtimeDeadline) {
        super.handleAttemptLockout(elapsedRealtimeDeadline);
        if (mA11Countdown != null) mA11Countdown.cancel();
        long remaining = elapsedRealtimeDeadline - SystemClock.elapsedRealtime();
        mA11Countdown = new CountDownTimer(Math.max(0, remaining), 1000) {
            @Override
            public void onTick(long ms) {
                int seconds = (int) ((ms + 999) / 1000);
                android.content.res.Resources res = mView.getResources();
                CharSequence text = seconds > 60
                        ? res.getQuantityString(R.plurals.smartiscan_kg_try_later_minute,
                                (seconds + 59) / 60, (seconds + 59) / 60)
                        : res.getQuantityString(R.plurals.smartiscan_kg_try_later, seconds, seconds);
                mView.mPad.setTip(text, true);
            }

            @Override
            public void onFinish() {
                mA11Countdown = null;
            }
        }.start();
    }

    @Override
    public void showMessage(CharSequence message, ColorStateList colorState, boolean animated) {
        super.showMessage(message, colorState, animated);
        if (mLockedOut || mShowingError || message == null || message.length() == 0) return;
        mView.mPad.setTip(message, colorState != null);
    }

    @Override
    public void onPause() {
        if (mA11Countdown != null) {
            mA11Countdown.cancel();
            mA11Countdown = null;
        }
        super.onPause();
    }

    @Override
    public boolean needsInput() {
        return false;
    }

    org.smartiscan.systemui.KeyguardSecurityStyle style() {
        return mView.mStyle;
    }
}
