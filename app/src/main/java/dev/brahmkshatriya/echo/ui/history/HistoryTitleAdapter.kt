package dev.brahmkshatriya.echo.ui.history

import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import androidx.core.view.isVisible
import androidx.core.widget.addTextChangedListener
import dev.brahmkshatriya.echo.databinding.ItemHistoryTitleBinding
import dev.brahmkshatriya.echo.ui.common.GridAdapter
import dev.brahmkshatriya.echo.utils.ui.AnimationUtils.animateVisibility
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimRecyclerAdapter
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimViewHolder

class HistoryTitleAdapter(
    private val onClearClick: () -> Unit,
    private val onSortClick: () -> Unit,
    private val onSearchChanged: (String?) -> Unit,
    private val onMicClick: () -> Unit,
) : ScrollAnimRecyclerAdapter<HistoryTitleAdapter.ViewHolder>(), GridAdapter {
    override val adapter = this
    override fun getSpanSize(position: Int, width: Int, count: Int) = count
    override fun getItemCount() = 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val holder = ViewHolder(parent)
        holder.binding.clearButton.setOnClickListener { onClearClick() }
        holder.binding.sortButton.setOnClickListener { onSortClick() }
        holder.binding.micButton.setOnClickListener { onMicClick() }
        holder.binding.searchClose.setOnClickListener {
            holder.binding.searchBarText.setText("")
            onSearchChanged(null)
        }
        holder.binding.searchButton.setOnClickListener {
            val showing = holder.binding.searchBarContainer.isVisible
            if (showing) {
                holder.binding.searchBarText.text?.clear()
                onSearchChanged(null)
            } else {
                holder.binding.searchBarText.requestFocus()
            }
            holder.binding.searchBarContainer.animateVisibility(!showing)
        }
        holder.binding.searchBarText.addTextChangedListener { text ->
            val query = text?.toString()?.takeIf { it.isNotBlank() }
            onSearchChanged(query)
            holder.binding.searchClose.isEnabled = !text.isNullOrBlank()
        }
        // [2026-12-16] Done or Enter only closes the keyboard (filtering already happens on each keystroke), same as
        // ButtonsAdapter's handler. Crashed before (1198, IllegalStateException "focus search returned a view that
        // wasn't able to take focus!"): with no handler, TextView.onEditorAction sent a fake Enter, onKeyUp's
        // focusSearch(FOCUS_DOWN) found an off-screen history row (LinearLayoutManager.onFocusSearchFailed), and that
        // row's requestFocus failed in touch mode. Returning true stops both the keyboard path and the hardware Enter
        // path (onKeyDown/onKeyUp return through the listener before focusSearch).
        holder.binding.searchBarText.setOnEditorActionListener { v, _, _ ->
            v.context.getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(v.windowToken, 0)
            true
        }
        return holder
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        super.onBindViewHolder(holder, position)
    }

    class ViewHolder(
        parent: ViewGroup,
        val binding: ItemHistoryTitleBinding = ItemHistoryTitleBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
    ) : ScrollAnimViewHolder(binding.root)
}
