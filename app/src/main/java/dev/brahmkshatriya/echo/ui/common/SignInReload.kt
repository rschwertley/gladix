package dev.brahmkshatriya.echo.ui.common

import dev.brahmkshatriya.echo.common.models.Metadata
import dev.brahmkshatriya.echo.extensions.db.ExtensionDatabase
import dev.brahmkshatriya.echo.extensions.db.models.CurrentUser
import dev.brahmkshatriya.echo.extensions.exceptions.AppException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * [2026-12-25] Tells a page that failed that it may try again because the user signed in or switched account. Used by
 * MediaDetailsViewModel and LyricsViewModel, whose failures are stored; feeds reload through FeedData.usersFlow already.
 * WHAT COUNTS: a write to CurrentUser, which only LoginViewModel (sign-in, account edit) and LoginUserListViewModel (switch,
 * remove) make. A silent renewal (ExtensionLoader's onUserRenewed) and a relabel write UserEntity only, so they never arrive here.
 * The accounts loading at cold start, or when a page opens, are the first emission, which is only remembered.
 * One emission per write, and a reload writes no account, so a reload that fails cannot start another.
 */
object SignInReload {

    // FeedData waits as long after the same write (its debounce): ExtensionLoader hands the account to the extension meanwhile.
    private const val HYDRATE_MS = 100L

    /** The accounts just signed in or switched to. Signing out emits nothing. */
    fun ExtensionDatabase.signIns(): Flow<List<CurrentUser>> = flow {
        var last: List<CurrentUser>? = null
        currentUsersFlow.collect { users ->
            val before = last
            last = users
            if (before == null) return@collect
            // Nothing different means the SAME account signed in again: "Logout and login" on an expired session deletes only the
            // UserEntity (LoginUserListViewModel.logout), so the same row is written back. The list cannot say which one it was.
            val written = if (users.toSet() == before.toSet()) users else users - before.toSet()
            val signedIn = written.filter { it.userId != null }
            if (signedIn.isEmpty()) return@collect
            delay(HYDRATE_MS)
            emit(signedIn)
        }
    }

    /** True if one of [failures] belongs to one of these accounts: the page's own extension, or the one the error names (Unified). */
    fun List<CurrentUser>.canFix(page: Metadata?, failures: List<Throwable>): Boolean {
        if (failures.isEmpty()) return false
        val named = failures.flatMap { failure -> generateSequence(failure) { it.cause }.take(MAX_CAUSES) }
            .filterIsInstance<AppException>().map { it.extension }
        return (named + listOfNotNull(page)).any { ext -> any { it.type == ext.type && it.extId == ext.id } }
    }

    private const val MAX_CAUSES = 20
}
