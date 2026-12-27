package dev.brahmkshatriya.echo.ui.extensions.login

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.RelativeSizeSpan
import android.text.style.UpdateAppearance
import dev.brahmkshatriya.echo.common.models.User
import dev.brahmkshatriya.echo.extensions.ExtensionLoader
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv

/**
 * An account's label for the account screens: its name, and its subtitle on a second, dimmed and
 * slightly smaller line when there is one. For extensions with several servers (OpenGonic) the
 * name says which server and the subtitle which user, so accounts with the same username can be
 * told apart.
 * ⚠️ OPENGONIC ONLY (2026-11-11, [showsDetail]). Every other extension gets its name alone, exactly as before, and no
 * "Switched to" message. No built-in sets User.subtitle (Deezer's DeezerApi.makeUser and its renewal, the test extension's
 * onLogin and WebView user; Offline and Unified have no login), but a third-party extension's subtitle could be an
 * email, a plan or an id, and nothing here can know which.
 */
object AccountLabel {
    // The same dimming as the subtitle in Settings → Extensions (item_login_user.xml)
    private const val SUBTITLE_ALPHA = 0.66f
    private const val SUBTITLE_SIZE = 0.85f

    // [2026-12-26] TV: full size, as 0.85 of the button's 18sp is under the smallest TV text (values/tv.xml), and dimmed less, as every
    // second line there (second_line_alpha).
    private const val SUBTITLE_ALPHA_TV = 0.85f
    private const val SUBTITLE_SIZE_TV = 1f

    // Whether this extension's accounts show their subtitle and announce a switch.
    fun showsDetail(extensionId: String?) = extensionId == ExtensionLoader.OPENGONIC_ID

    /**
     * [2026-11-14] Whether this extension does nothing without an account, so the account sheet hides its "Use without an
     * account" row (the user's decision; TV's toolbar Incognito icon is unchanged [CORRECTED 2026-12-26: gone
     * since Nov 29, and TV follows this rule everywhere]). Keyed on id because the extension API has
     * no such field (LoginClient and Metadata were read 2026-11-14), and no extension or shared API changes for it.
     * WHY THESE TWO: signed out, each throws ClientException.LoginRequired before any network call on every surface.
     * - Deezer, read 2026-11-14: setLoginUser(null) empties every credential, and DeezerExtension.handleArlExpiration, the
     *   first statement of loadHomeFeed, quickSearch, loadSearchFeed, loadSearchFeedTabs, loadLibraryFeed, loadTrack and
     *   loadStreamableMedia, then throws on the empty ARL with no email to re-login with.
     * - OpenGonic, from the user (its checkAuth); its source is not in this repo, so this half was not read here.
     * Every other extension with accounts keeps the row.
     */
    fun requiresAccount(extensionId: String?) =
        extensionId == ExtensionLoader.OPENGONIC_ID || extensionId == ExtensionLoader.DEEZER_ID

    // [CORRECTED 2026-11-13] "OpenGonic only" above holds on TV and in the Settings sheet. The account sheet on a PHONE passes
    // [detail] true for every extension (the user's decision, aligning them, audit item 2): any subtitle an extension sets is
    // shown. The concern recorded above (a third-party subtitle could be an email, a plan or an id) is accepted, not answered.
    fun User.accountLabel(
        context: Context, extensionId: String?, detail: Boolean = showsDetail(extensionId)
    ): CharSequence {
        if (!detail) return name
        val sub = subtitle?.takeIf { it.isNotBlank() } ?: return name
        val text = SpannableStringBuilder(name).append('\n')
        val start = text.length
        text.append(sub)
        val isTv = context.isTv()
        val size = if (isTv) SUBTITLE_SIZE_TV else SUBTITLE_SIZE
        text.setSpan(DimSpan(if (isTv) SUBTITLE_ALPHA_TV else SUBTITLE_ALPHA), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(RelativeSizeSpan(size), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }

    /**
     * The same account on one line, as plain text, for the "Switched to" message: "Home Gonic (alice · Gonic)", or the
     * name alone when there is no subtitle. Callers show that message only when [showsDetail].
     */
    fun User.accountLabelInline(): String {
        val sub = subtitle?.takeIf { it.isNotBlank() } ?: return name
        return "$name ($sub)"
    }

    // Dims whatever colour the view draws with, so it follows the button's checked/unchecked colour
    private class DimSpan(private val alpha: Float) : CharacterStyle(), UpdateAppearance {
        override fun updateDrawState(tp: TextPaint) {
            tp.alpha = (tp.alpha * alpha).toInt()
        }
    }
}
