/*
 * Smartiscan P1.4: controller of the A11 pattern page, following KeyguardPatternViewController: checking with
 * LockPatternChecker, failure reporting and lockout deadlines are the native APIs; patterns under 4 cells are
 * not reported (A16 rule, A11 reported them).
 */
package com.android.keyguard;

import android.content.res.ColorStateList;
import android.os.AsyncTask;
import android.os.CountDownTimer;
import android.os.SystemClock;

import com.android.internal.util.LatencyTracker;
import com.android.internal.widget.LockPatternChecker;
import com.android.internal.widget.LockPatternUtils;
import com.android.internal.widget.LockPatternView;
import com.android.internal.widget.LockscreenCredential;
import com.android.keyguard.KeyguardSecurityModel.SecurityMode;
import com.android.systemui.bouncer.ui.helper.BouncerHapticPlayer;
import com.android.systemui.classifier.FalsingClassifier;
import com.android.systemui.classifier.FalsingCollector;
import com.android.systemui.flags.FeatureFlags;
import com.android.systemui.user.domain.interactor.SelectedUserInteractor;

import org.smartiscan.systemui.KeyguardPatternGrid;
import org.smartiscan.systemui.R;

import java.util.ArrayList;
import java.util.List;

public class SmartiscanPatternViewController
        extends KeyguardInputViewController<SmartiscanPatternView> {
    /** A11: the wrong pattern stays 400 ms (with the shake), 2000 ms as a fallback. */
    private static final int WRONG_CLEAR_MS = 400;

    private final KeyguardUpdateMonitor mUpdateMonitor;
    private final LockPatternUtils mLockPatternUtils;
    private final LatencyTracker mLatencyTracker;
    private final FalsingCollector mFalsing;
    private AsyncTask<?, ?, ?> mPendingLockCheck;
    private CountDownTimer mCountdown;
    private boolean mLockedOut;
    private SmartiscanFingerprintTips mFingerprintTips;

    private final Runnable mClear = () -> mView.mPage.getGrid().clear();

    private final KeyguardPatternGrid.Listener mListener = new KeyguardPatternGrid.Listener() {
        @Override
        public void onPatternStart() {
            mView.removeCallbacks(mClear);
            mFalsing.avoidGesture();
        }

        @Override
        public void onCellAdded(List<Integer> cells) {
            getKeyguardSecurityCallback().userActivity();
            getKeyguardSecurityCallback().onUserInput();
        }

        @Override
        public void onPatternDetected(List<Integer> cells) {
            mUpdateMonitor.setCredentialAttempted();
            mView.mPage.getGrid().setInputEnabled(false);
            if (mPendingLockCheck != null) mPendingLockCheck.cancel(false);
            final int userId = mSelectedUserInteractor.getSelectedUserId();
            if (cells.size() < LockPatternUtils.MIN_PATTERN_REGISTER_FAIL) {
                if (cells.size() == 1) {
                    mFalsing.updateFalseConfidence(FalsingClassifier.Result.falsed(
                            0.7, getClass().getSimpleName(), "empty pattern input"));
                }
                mView.mPage.getGrid().setInputEnabled(true);
                onPatternChecked(userId, false, 0, false);
                return;
            }
            List<LockPatternView.Cell> pattern = new ArrayList<>(cells.size());
            for (int c : cells) pattern.add(LockPatternView.Cell.of(c / 3, c % 3, (byte) 3));
            mLatencyTracker.onActionStart(LatencyTracker.ACTION_CHECK_CREDENTIAL);
            mPendingLockCheck = LockPatternChecker.checkCredential(mLockPatternUtils,
                    LockscreenCredential.createPattern(pattern, (byte) 3), userId,
                    new LockPatternChecker.OnCheckCallback() {
                        @Override
                        public void onEarlyMatched() {
                            mLatencyTracker.onActionEnd(LatencyTracker.ACTION_CHECK_CREDENTIAL);
                            onPatternChecked(userId, true, 0, true);
                        }

                        @Override
                        public void onChecked(boolean matched, int timeoutMs) {
                            mView.mPage.getGrid().setInputEnabled(true);
                            mPendingLockCheck = null;
                            if (!matched) onPatternChecked(userId, false, timeoutMs, true);
                        }

                        @Override
                        public void onCancelled() {}
                    });
        }
    };

    protected SmartiscanPatternViewController(SmartiscanPatternView view,
            KeyguardUpdateMonitor keyguardUpdateMonitor, SecurityMode securityMode,
            LockPatternUtils lockPatternUtils, KeyguardSecurityCallback keyguardSecurityCallback,
            LatencyTracker latencyTracker, FalsingCollector falsingCollector,
            EmergencyButtonController emergencyButtonController,
            KeyguardMessageAreaController.Factory messageAreaControllerFactory,
            FeatureFlags featureFlags, SelectedUserInteractor selectedUserInteractor,
            BouncerHapticPlayer bouncerHapticPlayer) {
        super(view, securityMode, keyguardSecurityCallback, emergencyButtonController,
                messageAreaControllerFactory, featureFlags, selectedUserInteractor,
                bouncerHapticPlayer);
        mUpdateMonitor = keyguardUpdateMonitor;
        mLockPatternUtils = lockPatternUtils;
        mLatencyTracker = latencyTracker;
        mFalsing = falsingCollector;
    }

    private void onPatternChecked(int userId, boolean matched, int timeoutMs, boolean valid) {
        boolean dismissKeyguard = mSelectedUserInteractor.getSelectedUserId() == userId;
        KeyguardPatternGrid grid = mView.mPage.getGrid();
        if (matched) {
            mBouncerHapticPlayer.playAuthenticationFeedback(true);
            getKeyguardSecurityCallback().reportUnlockAttempt(userId, true, 0);
            if (dismissKeyguard) {
                grid.setMode(KeyguardPatternGrid.Mode.CORRECT);
                getKeyguardSecurityCallback().dismiss(true, userId, SecurityMode.Pattern);
            }
            return;
        }
        mBouncerHapticPlayer.playAuthenticationFeedback(false);
        grid.setMode(KeyguardPatternGrid.Mode.WRONG);
        if (valid) {
            getKeyguardSecurityCallback().reportUnlockAttempt(userId, false, timeoutMs);
            if (timeoutMs > 0) {
                handleAttemptLockout(mLockPatternUtils.setLockoutAttemptDeadline(userId, timeoutMs));
            }
        }
        if (!mLockedOut) {
            mView.mPage.setTip(mView.getResources().getString(R.string.smartiscan_kg_wrong_pattern), true);
        }
        mView.postDelayed(mClear, 2000);
        mView.mPage.shakeTip(() -> {
            mView.removeCallbacks(mClear);
            mView.postDelayed(mClear, 0);
            return kotlin.Unit.INSTANCE;
        });
    }

    private void handleAttemptLockout(long deadline) {
        mView.mPage.getGrid().setInputEnabled(false);
        mLockedOut = true;
        long remaining = deadline - SystemClock.elapsedRealtime();
        getKeyguardSecurityCallback().onAttemptLockoutStart((long) Math.ceil(remaining / 1000.0));
        if (mCountdown != null) mCountdown.cancel();
        mCountdown = new CountDownTimer(Math.max(0, remaining), 1000) {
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
                mCountdown = null;
                mLockedOut = false;
                mView.mPage.getGrid().setInputEnabled(true);
                showDefaultTip();
            }
        }.start();
    }

    private void showDefaultTip() {
        mView.mPage.setTip(mView.getResources().getString(R.string.smartiscan_kg_enter_pattern), false);
        int userId = mSelectedUserInteractor.getSelectedUserId();
        mView.mPage.setRebootTip(mUpdateMonitor.isUserUnlocked(userId) ? null
                : mView.getResources().getString(R.string.smartiscan_kg_reboot_tip));
    }

    @Override
    protected void onViewAttached() {
        super.onViewAttached();
        int userId = mSelectedUserInteractor.getSelectedUserId();
        KeyguardPatternGrid grid = mView.mPage.getGrid();
        grid.setListener(mListener);
        mFingerprintTips = new SmartiscanFingerprintTips(mUpdateMonitor, text -> {
            if (mLockedOut) return;
            mView.mPage.setTip(text, true);
            mView.mPage.shakeTip(() -> kotlin.Unit.INSTANCE);
        }, true).withResources(mView.getResources());
        mFingerprintTips.attach();
        grid.setStealth(!mLockPatternUtils.isVisiblePatternEnabled(userId));
        mView.mPage.getCancel().setOnClickListener(
                v -> getKeyguardSecurityCallback().onCancelClicked());
        long deadline = mLockPatternUtils.getLockoutAttemptDeadline(userId);
        if (deadline != 0) handleAttemptLockout(deadline); else showDefaultTip();
    }

    @Override
    protected void onViewDetached() {
        super.onViewDetached();
        mView.mPage.getGrid().setListener(null);
        mView.mPage.getCancel().setOnClickListener(null);
        if (mFingerprintTips != null) mFingerprintTips.detach();
        mFingerprintTips = null;
    }

    @Override
    public void reset() {
        super.reset();
        mView.mPage.getGrid().clear();
        mView.mPage.getGrid().setInputEnabled(!mLockedOut);
        if (!mLockedOut) showDefaultTip();
    }

    @Override
    public void onResume(int reason) {
        super.onResume(reason);
        long deadline = mLockPatternUtils.getLockoutAttemptDeadline(
                mSelectedUserInteractor.getSelectedUserId());
        if (deadline != 0 && !mLockedOut) handleAttemptLockout(deadline);
    }

    @Override
    public void onPause() {
        super.onPause();
        if (mCountdown != null) {
            mCountdown.cancel();
            mCountdown = null;
        }
        if (mPendingLockCheck != null) {
            mPendingLockCheck.cancel(false);
            mPendingLockCheck = null;
        }
        mView.removeCallbacks(mClear);
        mView.mPage.getGrid().clear();
    }

    @Override
    public void showMessage(CharSequence message, ColorStateList colorState, boolean animated) {
        if (mLockedOut || message == null || message.length() == 0) return;
        mView.mPage.setTip(message, colorState != null);
    }

    @Override
    public boolean needsInput() {
        return false;
    }

    @Override
    protected int getInitialMessageResId() {
        return 0;
    }

    org.smartiscan.systemui.KeyguardSecurityStyle style() {
        return mView.mStyle;
    }
}
