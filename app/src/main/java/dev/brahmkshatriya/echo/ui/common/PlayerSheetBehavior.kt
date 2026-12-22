package dev.brahmkshatriya.echo.ui.common

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.View
import com.google.android.material.bottomsheet.BottomSheetBehavior

/**
 * [2026-12-22] The phone player's sheet: it can be hidden by code, never by a finger. behavior_hideable must stay true (see
 * UiViewModel.applyPlayerBehaviorState), but Material then also lets a drag pull the mini player below its docked place.
 * With this off, a drag stops at the dock and a downward flick settles there (BottomSheetBehavior.canBeHiddenByDragging and
 * shouldHide). UiViewModel's phone force-route stays, for a hide from anywhere else.
 * ⚠️ RELIES ON A SWITCH MATERIAL KEEPS FOR ITSELF: isHideableWhenDragging is @RestrictTo(LIBRARY_GROUP) (Material 1.14.0,
 * BottomSheetBehavior.java:2303). RECHECK IT ON EVERY MATERIAL UPDATE: if it is renamed or removed, this stops compiling; if
 * Material stops asking it, the mini player can be dragged down again.
 * Named only in the two phone activity_main layouts. Kept in release builds by coordinatorlayout's own R8 rule.
 */
class PlayerSheetBehavior<V : View>(
    context: Context, attrs: AttributeSet?
) : BottomSheetBehavior<V>(context, attrs) {
    @SuppressLint("RestrictedApi")
    override fun isHideableWhenDragging() = false
}
