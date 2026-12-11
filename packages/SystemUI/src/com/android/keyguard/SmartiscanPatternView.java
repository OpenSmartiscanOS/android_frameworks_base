/*
 * Smartiscan P1.4: A11 KeyguardSmartisan pattern page.
 */
package com.android.keyguard;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import com.android.systemui.res.R;

import org.smartiscan.systemui.KeyguardPatternPage;
import org.smartiscan.systemui.KeyguardSecurityStyle;

/** A11 pattern page; the cells are checked by {@link SmartiscanPatternViewController} with the native APIs. */
public class SmartiscanPatternView extends KeyguardInputView {
    final KeyguardPatternPage mPage;
    final EmergencyButton mEmergencyButton;
    final KeyguardSecurityStyle mStyle;

    public SmartiscanPatternView(Context context, KeyguardSecurityStyle style) {
        super(context);
        mStyle = style;
        setOrientation(LinearLayout.VERTICAL);
        mPage = new KeyguardPatternPage(context, style);
        addView(mPage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        BouncerKeyguardMessageArea messageArea = new BouncerKeyguardMessageArea(context, null);
        messageArea.setId(R.id.bouncer_message_area);
        messageArea.setVisibility(View.GONE);
        addView(messageArea, new LinearLayout.LayoutParams(0, 0));
        mEmergencyButton = new EmergencyButton(context);
        mEmergencyButton.setId(R.id.emergency_call_button);
        mPage.styleEmergencyButton(mEmergencyButton);
    }

    @Override
    boolean startDisappearAnimation(Runnable finishRunnable) {
        return SmartiscanSecurityViews.slideOutOnSuccess(this, finishRunnable);
    }

    @Override
    CharSequence getTitle() {
        return getContext().getString(
                com.android.internal.R.string.keyguard_accessibility_pattern_unlock);
    }
}
