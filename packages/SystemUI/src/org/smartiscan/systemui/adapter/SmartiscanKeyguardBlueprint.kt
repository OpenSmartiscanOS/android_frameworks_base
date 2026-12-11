package org.smartiscan.systemui.adapter

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.keyguard.domain.interactor.KeyguardTransitionInteractor
import com.android.systemui.keyguard.shared.model.KeyguardBlueprint
import com.android.systemui.keyguard.shared.model.KeyguardSection
import com.android.systemui.keyguard.shared.model.KeyguardState
import com.android.systemui.keyguard.ui.view.layout.sections.AccessibilityActionsSection
import com.android.systemui.keyguard.ui.view.layout.sections.AodBurnInSection
import com.android.systemui.keyguard.ui.view.layout.sections.AodNotificationIconsSection
import com.android.systemui.keyguard.ui.view.layout.sections.AodPromotedNotificationSection
import com.android.systemui.keyguard.ui.view.layout.sections.DefaultNotificationStackScrollLayoutSection
import com.android.systemui.keyguard.ui.view.layout.sections.DefaultStatusBarSection
import com.android.systemui.keyguard.ui.view.layout.sections.DefaultUdfpsAccessibilityOverlaySection
import com.android.systemui.keyguard.ui.view.layout.sections.removeView
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.smartiscan.systemui.KeyguardMainView
import org.smartiscan.systemui.KeyguardStyle
import org.smartiscan.systemui.KeyguardWallpaperView
import org.smartiscan.systemui.R

/**
 * P1.4: the A11 lockscreen as a native blueprint. Chosen by KeyguardBlueprintInteractor while
 * [KeyguardCache] is active (smartiscan_keyguard on, theme art present). A11 has no lockscreen clock plugin,
 * smartspace, shortcuts, indication text or lock icon, so those native sections are left out.
 */
@SysUISingleton
class SmartiscanKeyguardBlueprint @Inject constructor(
    accessibilityActionsSection: AccessibilityActionsSection,
    defaultStatusBarSection: DefaultStatusBarSection,
    defaultNotificationStackScrollLayoutSection: DefaultNotificationStackScrollLayoutSection,
    aodNotificationIconsSection: AodNotificationIconsSection,
    aodPromotedNotificationSection: AodPromotedNotificationSection,
    aodBurnInSection: AodBurnInSection,
    mainSection: SmartiscanKeyguardSection,
    udfpsAccessibilityOverlaySection: DefaultUdfpsAccessibilityOverlaySection,
) : KeyguardBlueprint {
    override val id: String = ID

    override val sections = listOf(
        accessibilityActionsSection,
        defaultStatusBarSection,
        defaultNotificationStackScrollLayoutSection,
        aodNotificationIconsSection,
        aodPromotedNotificationSection,
        aodBurnInSection,
        mainSection,
        udfpsAccessibilityOverlaySection,
    )

    companion object {
        const val ID = "smartiscan"
    }
}

/**
 * A11 main page in KeyguardRootView, and the A11 wallpaper (KeyguardViewPager) in the shade window just
 * below the notification panel, so that the keyguard status bar and the shade stay above it.
 */
class SmartiscanKeyguardSection @Inject constructor(
    private val transitionInteractor: KeyguardTransitionInteractor,
    @Application private val scope: CoroutineScope,
) : KeyguardSection() {
    private var job: Job? = null
    private var wallpaperView: KeyguardWallpaperView? = null
    private var preDraw: ViewTreeObserver.OnPreDrawListener? = null
    private var main: KeyguardMainView? = null
    private var mainStyle: KeyguardStyle? = null
    private var hiddenByState = false

    override fun addViews(constraintLayout: ConstraintLayout) {
        val holder = FrameLayout(constraintLayout.context).apply {
            id = R.id.smartiscan_keyguard_main
            clipChildren = false
        }
        constraintLayout.addView(holder)
        val window = constraintLayout.parent as? ViewGroup ?: return
        val panel = window.findViewById<View>(com.android.systemui.res.R.id.notification_panel)
        val index = window.indexOfChild(panel).takeIf { it >= 0 } ?: return
        val wallpaper = KeyguardWallpaperView(constraintLayout.context).apply {
            id = R.id.smartiscan_keyguard_wallpaper
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        window.addView(wallpaper, index, ViewGroup.LayoutParams(-1, -1))
        wallpaperView = wallpaper
        // Follows KeyguardRootView visibility and alpha (shade expansion, unlock, occlusion); no extra state.
        val listener = ViewTreeObserver.OnPreDrawListener {
            val shown = constraintLayout.isShown && !hiddenByState
            val visibility = if (shown) View.VISIBLE else View.INVISIBLE
            if (wallpaper.visibility != visibility) wallpaper.visibility = visibility
            if (wallpaper.alpha != constraintLayout.alpha) wallpaper.alpha = constraintLayout.alpha
            true
        }
        constraintLayout.viewTreeObserver.addOnPreDrawListener(listener)
        preDraw = listener
    }

    override fun bindData(constraintLayout: ConstraintLayout) {
        job?.cancel()
        val holder = constraintLayout.findViewById<FrameLayout>(R.id.smartiscan_keyguard_main) ?: return
        job = scope.launch {
            combine(KeyguardCache.state, transitionInteractor.startedKeyguardTransitionStep) { s, step ->
                s to step.to
            }.collect { (s, to) ->
                hiddenByState = to in HIDDEN
                val style = s.style
                if (style == null) {
                    holder.removeAllViews(); main = null; mainStyle = null
                } else {
                    if (mainStyle !== style) {
                        holder.removeAllViews()
                        main = KeyguardMainView(holder.context, style).also {
                            it.setButtonLabels(holder.context.getString(R.string.smartiscan_kg_widget),
                                holder.context.getString(R.string.smartiscan_kg_camera))
                            holder.addView(it, FrameLayout.LayoutParams(-1, -1))
                        }
                        mainStyle = style
                    }
                    main?.let { v ->
                        s.text?.let(v::setText)
                        v.setLightWallpaper(s.lightWallpaper)
                    }
                }
                holder.visibility = if (hiddenByState) View.INVISIBLE else View.VISIBLE
                wallpaperView?.bitmap = s.wallpaper
                constraintLayout.invalidate()
            }
        }
    }

    override fun applyConstraints(constraintSet: ConstraintSet) {
        constraintSet.apply {
            constrainWidth(R.id.smartiscan_keyguard_main, ConstraintSet.MATCH_CONSTRAINT)
            constrainHeight(R.id.smartiscan_keyguard_main, ConstraintSet.MATCH_CONSTRAINT)
            connect(R.id.smartiscan_keyguard_main, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(R.id.smartiscan_keyguard_main, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID,
                ConstraintSet.BOTTOM)
            connect(R.id.smartiscan_keyguard_main, ConstraintSet.START, ConstraintSet.PARENT_ID,
                ConstraintSet.START)
            connect(R.id.smartiscan_keyguard_main, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
        }
    }

    override fun removeViews(constraintLayout: ConstraintLayout) {
        job?.cancel()
        job = null
        preDraw?.let { constraintLayout.viewTreeObserver.removeOnPreDrawListener(it) }
        preDraw = null
        wallpaperView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        wallpaperView = null
        main = null
        mainStyle = null
        constraintLayout.removeView(R.id.smartiscan_keyguard_main)
    }

    private companion object {
        val HIDDEN = setOf(KeyguardState.OFF, KeyguardState.DOZING, KeyguardState.AOD, KeyguardState.DREAMING,
            KeyguardState.GLANCEABLE_HUB)
    }
}
