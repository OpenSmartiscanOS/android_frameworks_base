/*
 * Smartiscan P1.4: A11 KeyguardSmartisan complex password page on the native password logic.
 */
package com.android.keyguard;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import com.android.internal.widget.LockscreenCredential;
import com.android.systemui.res.R;

import org.smartiscan.systemui.KeyguardPasswordPage;
import org.smartiscan.systemui.KeyguardSecurityStyle;

public class SmartiscanPasswordView extends KeyguardAbsKeyInputView {
    final KeyguardPasswordPage mPage;
    final EmergencyButton mEmergencyButton;
    final KeyguardSecurityStyle mStyle;

    public SmartiscanPasswordView(Context context, KeyguardSecurityStyle style) {
        super(context);
        mStyle = style;
        setOrientation(LinearLayout.VERTICAL);
        mPage = new KeyguardPasswordPage(context, style);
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
    protected int getPasswordTextViewId() {
        return View.NO_ID;
    }

    @Override
    protected void resetState() {
        mPage.getField().setEnabled(true);
        if (isShown()) mPage.getField().requestFocus();
    }

    @Override
    protected void resetPasswordText(boolean animate, boolean announce) {
        mPage.getField().setText("");
    }

    @Override
    protected LockscreenCredential getEnteredCredential() {
        return LockscreenCredential.createPasswordOrNone(mPage.getField().getText());
    }

    @Override
    protected void setPasswordEntryEnabled(boolean enabled) {
        mPage.getField().setEnabled(enabled);
    }

    @Override
    protected void setPasswordEntryInputEnabled(boolean enabled) {
        mPage.getField().setEnabled(enabled);
        // Disabling drops the focus; take it back so that typing continues after a check.
        if (enabled && isShown()) mPage.getField().requestFocus();
    }

    @Override
    protected int getPromptReasonStringRes(int reason) {
        return 0;
    }

    @Override
    boolean startDisappearAnimation(Runnable finishRunnable) {
        return SmartiscanSecurityViews.slideOutOnSuccess(this, finishRunnable);
    }

    @Override
    CharSequence getTitle() {
        return getContext().getString(
                com.android.internal.R.string.keyguard_accessibility_password_unlock);
    }
}
