/*
 * Smartiscan P1.4: controller of the A11 SIM PIN / PUK pages. The codes go to the modem through the same
 * TelephonyManager calls as the native KeyguardSimPin/PukViewController (supplyIccLockPin / Puk, PinResult);
 * remaining attempts come from the modem and are not cached. Dual SIM: one card after the other (native,
 * user 2026-12-11).
 */
package com.android.keyguard;

import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.telephony.PinResult;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.util.Log;

import com.android.keyguard.KeyguardSecurityModel.SecurityMode;
import com.android.systemui.bouncer.ui.helper.BouncerHapticPlayer;
import com.android.systemui.classifier.FalsingCollector;
import com.android.systemui.flags.FeatureFlags;
import com.android.systemui.user.domain.interactor.SelectedUserInteractor;

import org.smartiscan.systemui.KeyguardSimPad;
import org.smartiscan.systemui.R;

public class SmartiscanSimViewController extends KeyguardInputViewController<SmartiscanSimView> {
    private static final String TAG = "SmartiscanSim";
    private enum Step { ENTER_PUK, ENTER_PIN, CONFIRM_PIN }

    private final KeyguardUpdateMonitor mUpdateMonitor;
    private final TelephonyManager mTelephonyManager;
    private final FalsingCollector mFalsing;
    private int mSubId = SubscriptionManager.INVALID_SUBSCRIPTION_ID;
    private boolean mChecking;
    private Step mStep = Step.ENTER_PUK;
    private String mPuk;
    private String mNewPin;

    private final KeyguardSimPad.Listener mListener = new KeyguardSimPad.Listener() {
        @Override
        public void onDigit(int digit) {
            if (mView.append(digit)) userInput();
        }

        @Override
        public void onDelete() {
            mView.delete();
            userInput();
        }

        @Override
        public void onConfirm() {
            submit();
        }

        @Override
        public void onKeyDown() {
            mFalsing.avoidGesture();
            mView.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
        }
    };

    protected SmartiscanSimViewController(SmartiscanSimView view,
            KeyguardUpdateMonitor keyguardUpdateMonitor, SecurityMode securityMode,
            KeyguardSecurityCallback keyguardSecurityCallback,
            KeyguardMessageAreaController.Factory messageAreaControllerFactory,
            TelephonyManager telephonyManager, FalsingCollector falsingCollector,
            EmergencyButtonController emergencyButtonController, FeatureFlags featureFlags,
            SelectedUserInteractor selectedUserInteractor,
            BouncerHapticPlayer bouncerHapticPlayer) {
        super(view, securityMode, keyguardSecurityCallback, emergencyButtonController,
                messageAreaControllerFactory, featureFlags, selectedUserInteractor,
                bouncerHapticPlayer);
        mUpdateMonitor = keyguardUpdateMonitor;
        mTelephonyManager = telephonyManager;
        mFalsing = falsingCollector;
    }

    private void userInput() {
        getKeyguardSecurityCallback().userActivity();
        getKeyguardSecurityCallback().onUserInput();
    }

    private Resources res() {
        return mView.getResources();
    }

    @Override
    protected void onViewAttached() {
        super.onViewAttached();
        mView.mPad.setListener(mListener);
        if (mView.mPuk) mView.mPad.getTitle().setText(textOr(R.string.smartiscan_kg_sim_puk));
        resetState();
    }

    @Override
    protected void onViewDetached() {
        super.onViewDetached();
        mView.mPad.setListener(null);
    }

    private CharSequence textOr(int id) {
        return res().getString(id);
    }

    @Override
    public void onResume(int reason) {
        super.onResume(reason);
        resetState();
    }

    @Override
    public void reset() {
        super.reset();
        resetState();
    }

    private void resetState() {
        mSubId = mUpdateMonitor.getNextSubIdForState(mView.mPuk
                ? TelephonyManager.SIM_STATE_PUK_REQUIRED : TelephonyManager.SIM_STATE_PIN_REQUIRED);
        mView.clear();
        mView.mPad.setInputEnabled(!mChecking);
        if (!mView.mPuk) {
            mView.mPad.setTip(textOr(R.string.smartiscan_kg_sim_pin), false);
        } else {
            mStep = Step.ENTER_PUK;
            mPuk = null;
            mNewPin = null;
            mView.mPad.setTip(textOr(R.string.smartiscan_kg_puk_enter_puk), false);
        }
    }

    private void fail(CharSequence text) {
        mBouncerHapticPlayer.playAuthenticationFeedback(false);
        mView.mPad.showError(text, () -> {
            resetState();
            return kotlin.Unit.INSTANCE;
        });
    }

    private void submit() {
        if (mChecking) return;
        int length = mView.length();
        if (!mView.mPuk) {
            if (length < 4 || length > 8) {
                mView.clear();
                fail(textOr(R.string.smartiscan_kg_sim_pin_invalid));
                return;
            }
            check(null, mView.take());
            return;
        }
        switch (mStep) {
            case ENTER_PUK:
                if (length != 8) {
                    mView.clear();
                    fail(textOr(R.string.smartiscan_kg_sim_puk_invalid));
                    return;
                }
                mPuk = mView.take();
                mStep = Step.ENTER_PIN;
                mView.mPad.setTip(textOr(R.string.smartiscan_kg_puk_enter_pin), false);
                break;
            case ENTER_PIN:
                if (length < 4 || length > 8) {
                    mView.clear();
                    mView.mPad.setTip(textOr(R.string.smartiscan_kg_sim_pin_invalid), true);
                    return;
                }
                mNewPin = mView.take();
                mStep = Step.CONFIRM_PIN;
                mView.mPad.setTip(textOr(R.string.smartiscan_kg_puk_confirm_pin), false);
                break;
            case CONFIRM_PIN:
                String confirm = mView.take();
                if (!confirm.equals(mNewPin)) {
                    // A11: a mismatch goes back to entering the new PIN.
                    mStep = Step.ENTER_PIN;
                    mNewPin = null;
                    mView.mPad.setTip(textOr(R.string.smartiscan_kg_puk_pin_mismatch), true);
                    return;
                }
                check(mPuk, mNewPin);
                break;
        }
    }

    /** [puk] null: PIN check. Runs the modem call off the main thread, as the native CheckSimPin/Puk. */
    private void check(String puk, String pin) {
        final int subId = mSubId;
        mChecking = true;
        mView.mPad.setInputEnabled(false);
        mView.mPad.setTip(textOr(R.string.smartiscan_kg_sim_unlocking), false);
        new Thread(() -> {
            TelephonyManager tm = mTelephonyManager.createForSubscriptionId(subId);
            PinResult result;
            try {
                result = puk == null ? tm.supplyIccLockPin(pin) : tm.supplyIccLockPuk(puk, pin);
            } catch (RuntimeException e) {
                Log.w(TAG, "SIM check failed: " + e);
                result = PinResult.getDefaultFailedResult();
            }
            final PinResult r = result;
            mView.post(() -> onResult(subId, puk != null, r));
        }, TAG).start();
    }

    private void onResult(int subId, boolean puk, PinResult result) {
        mChecking = false;
        if (result.getResult() == PinResult.PIN_RESULT_TYPE_SUCCESS) {
            mUpdateMonitor.reportSimUnlocked(subId);
            getKeyguardSecurityCallback().dismiss(true, mSelectedUserInteractor.getSelectedUserId(),
                    getSecurityMode());
            return;
        }
        int remaining = result.getAttemptsRemaining();
        CharSequence text;
        if (result.getResult() == PinResult.PIN_RESULT_TYPE_INCORRECT) {
            if (!puk) {
                text = remaining == 0 ? textOr(R.string.smartiscan_kg_sim_pin_pukked)
                        : remaining > 0 ? res().getQuantityString(
                                R.plurals.smartiscan_kg_sim_pin_remaining, remaining, remaining)
                        : textOr(R.string.smartiscan_kg_sim_pin_failed);
            } else {
                text = remaining == 0 ? textOr(R.string.smartiscan_kg_sim_puk_dead)
                        : remaining > 0 ? res().getQuantityString(
                                R.plurals.smartiscan_kg_sim_puk_remaining, remaining, remaining)
                        : textOr(R.string.smartiscan_kg_sim_puk_failed);
            }
        } else {
            text = textOr(puk ? R.string.smartiscan_kg_sim_puk_failed
                    : R.string.smartiscan_kg_sim_pin_failed);
        }
        fail(text);
    }

    @Override
    public void showMessage(CharSequence message, ColorStateList colorState, boolean animated) {
        if (mChecking || message == null || message.length() == 0) return;
        mView.mPad.setTip(message, colorState != null);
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
