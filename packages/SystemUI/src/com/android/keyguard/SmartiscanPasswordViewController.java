/*
 * Smartiscan P1.4: controller of the A11 complex password page; checking, reporting and lockout are the
 * native KeyguardAbsKeyInputViewController code.
 */
package com.android.keyguard;

import android.content.res.ColorStateList;
import android.os.CountDownTimer;
import android.os.SystemClock;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;

import com.android.internal.util.LatencyTracker;
import com.android.internal.widget.LockPatternUtils;
import com.android.keyguard.KeyguardSecurityModel.SecurityMode;
import com.android.systemui.bouncer.ui.helper.BouncerHapticPlayer;
import com.android.systemui.classifier.FalsingCollector;
import com.android.systemui.flags.FeatureFlags;
import com.android.systemui.user.domain.interactor.SelectedUserInteractor;
import com.android.systemui.util.wrapper.LockPatternCheckerWrapper;

import org.smartiscan.systemui.R;

public class SmartiscanPasswordViewController
        extends KeyguardAbsKeyInputViewController<SmartiscanPasswordView> {
    private final KeyguardUpdateMonitor mUpdateMonitor;
    private CountDownTimer mA11Countdown;
    private SmartiscanFingerprintTips mFingerprintTips;
    private boolean mShowingError;

    protected SmartiscanPasswordViewController(SmartiscanPasswordView view,
            KeyguardUpdateMonitor keyguardUpdateMonitor, SecurityMode securityMode,
            LockPatternUtils lockPatternUtils, KeyguardSecurityCallback keyguardSecurityCallback,
            KeyguardMessageAreaController.Factory messageAreaControllerFactory,
            LatencyTracker latencyTracker, FalsingCollector falsingCollector,
            EmergencyButtonController emergencyButtonController, FeatureFlags featureFlags,
            SelectedUserInteractor selectedUserInteractor, BouncerHapticPlayer bouncerHapticPlayer,
            UserActivityNotifier userActivityNotifier,
            LockPatternCheckerWrapper lockPatternCheckerWrapper) {
        super(view, keyguardUpdateMonitor, securityMode, lockPatternUtils, keyguardSecurityCallback,
                messageAreaControllerFactory, latencyTracker, falsingCollector,
                emergencyButtonController, featureFlags, selectedUserInteractor, bouncerHapticPlayer,
                userActivityNotifier, lockPatternCheckerWrapper);
        mUpdateMonitor = keyguardUpdateMonitor;
    }

    @Override
    protected void onViewAttached() {
        super.onViewAttached();
        mView.mPage.getField().setOnEditorActionListener((v, actionId, event) -> {
            boolean ime = actionId == EditorInfo.IME_NULL || actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_ACTION_NEXT;
            if (ime || (event != null && event.getAction() == android.view.KeyEvent.ACTION_DOWN)) {
                verifyPasswordAndUnlock();
                return true;
            }
            return false;
        });
        mView.mPage.getField().addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                if (s.length() > 0) onUserInput();
            }
        });
        mView.mPage.getCancel().setOnClickListener(
                v -> getKeyguardSecurityCallback().onCancelClicked());
        mFingerprintTips = new SmartiscanFingerprintTips(mUpdateMonitor, text -> {
            if (mLockedOut) return;
            mView.mPage.setTip(text, true);
            mView.mPage.shakeTip(() -> kotlin.Unit.INSTANCE);
        }, false).withResources(mView.getResources());
        mFingerprintTips.attach();
        resetState();
    }

    @Override
    protected void onViewDetached() {
        super.onViewDetached();
        mView.mPage.getField().setOnEditorActionListener(null);
        mView.mPage.getCancel().setOnClickListener(null);
        if (mFingerprintTips != null) mFingerprintTips.detach();
        mFingerprintTips = null;
    }

    @Override
    public void onResume(int reason) {
        super.onResume(reason);
        {
            // A11 showSoftInput once the page is revealed.
            mView.post(() -> {
                if (!mView.isShown()) return;
                mView.mPage.getField().requestFocus();
                if (mView.getWindowInsetsController() != null) {
                    mView.getWindowInsetsController().show(WindowInsets.Type.ime());
                }
            });
        }
    }

    @Override
    public void onPause() {
        if (mA11Countdown != null) {
            mA11Countdown.cancel();
            mA11Countdown = null;
        }
        if (mView.getWindowInsetsController() != null) {
            mView.getWindowInsetsController().hide(WindowInsets.Type.ime());
        }
        super.onPause();
    }

    /**
     * KeyguardSmartisan-15 cloud lock (A11 phone_locked_by_cloud): the password page asks for the password set
     * for Find My Phone. The cloud side that sets it is not connected yet (user 2026-12-11: UI and interface).
     */
    static final String CLOUD_LOCKED = "smartiscan_keyguard_cloud_locked";

    private boolean cloudLocked() {
        return android.provider.Settings.Global.getInt(mView.getContext().getContentResolver(),
                CLOUD_LOCKED, 0) == 1;
    }

    @Override
    void onPasswordChecked(int userId, boolean matched, int timeoutMs, boolean isValidPassword) {
        if (matched) {
            final android.content.ContentResolver resolver = mView.getContext().getContentResolver();
            android.os.AsyncTask.THREAD_POOL_EXECUTOR.execute(() -> {
                if (android.provider.Settings.Global.getInt(resolver, CLOUD_LOCKED, 0) == 1) {
                    android.provider.Settings.Global.putInt(resolver, CLOUD_LOCKED, 0);
                }
            });
        }
        super.onPasswordChecked(userId, matched, timeoutMs, isValidPassword);
    }

    @Override
    void resetState() {
        mView.resetState();
        if (mLockedOut) return;
        mView.mPage.setTip(mView.getResources().getString(cloudLocked()
                ? R.string.smartiscan_kg_cloud_locked : R.string.smartiscan_kg_enter_password), false);
        int userId = mSelectedUserInteractor.getSelectedUserId();
        mView.mPage.setRebootTip(mUpdateMonitor.isUserUnlocked(userId) ? null
                : mView.getResources().getString(R.string.smartiscan_kg_reboot_tip));
    }

    @Override
    protected int getInitialMessageResId() {
        return 0;
    }

    @Override
    protected void startErrorAnimation() {
        if (!mLockedOut) {
            mView.mPage.setTip(mView.getResources().getString(R.string.smartiscan_kg_wrong_password), true);
        }
        mShowingError = true;
        mView.mPage.shakeTip(() -> {
            mShowingError = false;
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
                mView.mPage.setTip(seconds > 60
                        ? res.getQuantityString(R.plurals.smartiscan_kg_try_later_minute,
                                (seconds + 59) / 60, (seconds + 59) / 60)
                        : res.getQuantityString(R.plurals.smartiscan_kg_try_later, seconds, seconds),
                        true);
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
        mView.mPage.setTip(message, colorState != null);
    }

    @Override
    public boolean needsInput() {
        return true;
    }

    org.smartiscan.systemui.KeyguardSecurityStyle style() {
        return mView.mStyle;
    }
}
