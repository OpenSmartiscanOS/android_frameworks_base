/*
 * Smartiscan P1.4: A11 KeyguardSmartisan SIM PIN / PUK pages (KeyguardSmartisan-10).
 */
package com.android.keyguard;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import com.android.systemui.res.R;

import org.smartiscan.systemui.KeyguardSecurityStyle;
import org.smartiscan.systemui.KeyguardSimPad;

public class SmartiscanSimView extends KeyguardInputView {
    static final int MAX_DIGITS = 16;

    final KeyguardSimPad mPad;
    final EmergencyButton mEmergencyButton;
    final KeyguardSecurityStyle mStyle;
    final boolean mPuk;
    private final char[] mDigits = new char[MAX_DIGITS];
    private int mLength;

    public SmartiscanSimView(Context context, KeyguardSecurityStyle style, boolean puk) {
        super(context);
        mStyle = style;
        mPuk = puk;
        setOrientation(LinearLayout.VERTICAL);
        mPad = new KeyguardSimPad(context, style, puk);
        addView(mPad, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        BouncerKeyguardMessageArea messageArea = new BouncerKeyguardMessageArea(context, null);
        messageArea.setId(R.id.bouncer_message_area);
        messageArea.setVisibility(View.GONE);
        addView(messageArea, new LinearLayout.LayoutParams(0, 0));
        mEmergencyButton = new EmergencyButton(context);
        mEmergencyButton.setId(R.id.emergency_call_button);
        mPad.styleEmergencyKey(mEmergencyButton);
    }

    int length() {
        return mLength;
    }

    boolean append(int digit) {
        if (mLength >= MAX_DIGITS) return false;
        mDigits[mLength++] = (char) ('0' + digit);
        mPad.setEntered(mLength);
        return true;
    }

    void delete() {
        if (mLength == 0) return;
        mDigits[--mLength] = 0;
        mPad.setEntered(mLength);
    }

    /** The entered code; the buffer is cleared. */
    String take() {
        String code = new String(mDigits, 0, mLength);
        clear();
        return code;
    }

    void clear() {
        java.util.Arrays.fill(mDigits, (char) 0);
        mLength = 0;
        mPad.setEntered(0);
    }

    @Override
    boolean startDisappearAnimation(Runnable finishRunnable) {
        return SmartiscanSecurityViews.slideOutOnSuccess(this, finishRunnable);
    }

    @Override
    CharSequence getTitle() {
        return getContext().getString(mPuk
                ? com.android.internal.R.string.keyguard_accessibility_sim_puk_unlock
                : com.android.internal.R.string.keyguard_accessibility_sim_pin_unlock);
    }
}
