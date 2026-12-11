/*
 * Smartiscan P1.4: A11 KeyguardSmartisan easy password page on the native PIN logic.
 */
package com.android.keyguard;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import com.android.internal.widget.LockscreenCredential;
import com.android.systemui.res.R;

import org.smartiscan.systemui.KeyguardPinPad;
import org.smartiscan.systemui.KeyguardSecurityStyle;

/**
 * A11 easy password page (KeyguardPINView, easy_password_keyboard). The entered digits live only here and are
 * handed to the native {@link KeyguardAbsKeyInputViewController} as a {@link LockscreenCredential}; checking,
 * failure reporting and lockout are native.
 */
public class SmartiscanPinView extends KeyguardAbsKeyInputView {
    static final int MAX_DIGITS = 16;

    final KeyguardPinPad mPad;
    final EmergencyButton mEmergencyButton;
    final KeyguardSecurityStyle mStyle;
    private final char[] mDigits = new char[MAX_DIGITS];
    private int mLength;

    public SmartiscanPinView(Context context, KeyguardSecurityStyle style) {
        super(context);
        mStyle = style;
        setOrientation(LinearLayout.VERTICAL);
        mPad = new KeyguardPinPad(context, style);
        addView(mPad, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        // The native message area must exist (controllers write to it); A11 shows its own tip instead.
        BouncerKeyguardMessageArea messageArea = new BouncerKeyguardMessageArea(context, null);
        messageArea.setId(R.id.bouncer_message_area);
        messageArea.setVisibility(View.GONE);
        addView(messageArea, new LinearLayout.LayoutParams(0, 0));
        mEmergencyButton = new EmergencyButton(context);
        mEmergencyButton.setId(R.id.emergency_call_button);
        mPad.styleEmergencyKey(mEmergencyButton);
    }

    int getLength() {
        return mLength;
    }

    boolean appendDigit(int digit) {
        if (mLength >= MAX_DIGITS) return false;
        mDigits[mLength++] = (char) ('0' + digit);
        mPad.setEntered(mLength);
        return true;
    }

    void deleteDigit() {
        if (mLength == 0) return;
        mDigits[--mLength] = 0;
        mPad.setEntered(mLength);
    }

    @Override
    public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        // Hardware keyboards: digits, delete and enter, as the native PIN page.
        if (android.view.KeyEvent.isConfirmKey(keyCode) || keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (mLength > 0) mPad.confirm();
            return true;
        }
        if (keyCode == android.view.KeyEvent.KEYCODE_DEL) {
            mPad.delete();
            return true;
        }
        int digit = keyCode >= android.view.KeyEvent.KEYCODE_0 && keyCode <= android.view.KeyEvent.KEYCODE_9
                ? keyCode - android.view.KeyEvent.KEYCODE_0
                : keyCode >= android.view.KeyEvent.KEYCODE_NUMPAD_0
                        && keyCode <= android.view.KeyEvent.KEYCODE_NUMPAD_9
                        ? keyCode - android.view.KeyEvent.KEYCODE_NUMPAD_0 : -1;
        if (digit >= 0) {
            mPad.digit(digit);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected int getPasswordTextViewId() {
        return View.NO_ID;
    }

    @Override
    protected void resetState() {
        mPad.setInputEnabled(true);
    }

    @Override
    protected void resetPasswordText(boolean animate, boolean announce) {
        java.util.Arrays.fill(mDigits, (char) 0);
        mLength = 0;
        mPad.setEntered(0);
    }

    @Override
    protected LockscreenCredential getEnteredCredential() {
        return LockscreenCredential.createPinOrNone(new String(mDigits, 0, mLength));
    }

    @Override
    protected void setPasswordEntryEnabled(boolean enabled) {
        mPad.setInputEnabled(enabled);
    }

    @Override
    protected void setPasswordEntryInputEnabled(boolean enabled) {
        mPad.setInputEnabled(enabled);
    }

    @Override
    protected int getPromptReasonStringRes(int reason) {
        return 0;
    }

    @Override
    protected int getWrongPasswordStringId() {
        return R.string.kg_wrong_pin;
    }

    @Override
    boolean startDisappearAnimation(Runnable finishRunnable) {
        return SmartiscanSecurityViews.slideOutOnSuccess(this, finishRunnable);
    }

    @Override
    CharSequence getTitle() {
        return getContext().getString(com.android.internal.R.string.keyguard_accessibility_pin_unlock);
    }
}
