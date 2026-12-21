package dev.brahmkshatriya.echo.ui.extensions.add

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.ImageHolder.Companion.toImageHolder
import dev.brahmkshatriya.echo.databinding.ItemExtensionAddBinding
import dev.brahmkshatriya.echo.databinding.ItemExtensionAddFooterBinding
import dev.brahmkshatriya.echo.databinding.ItemExtensionAddHeaderBinding
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadAsCircle
import dev.brahmkshatriya.echo.utils.ui.UiUtils.dpToPx
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import dev.brahmkshatriya.echo.utils.ui.scrolling.ScrollAnimViewHolder
import dev.brahmkshatriya.echo.utils.ui.UiUtils.setTvRowRing

class ExtensionsAddListAdapter(
    val listener: Listener
) : ListAdapter<ExtensionsAddListAdapter.Item, ExtensionsAddListAdapter.ViewHolder>(DiffCallback) {

    data class Item(
        val item: AddViewModel.ExtensionAssetResponse,
        val isChecked: Boolean,
        val isInstalled: Boolean
    )

    object DiffCallback : DiffUtil.ItemCallback<Item>() {
        override fun areItemsTheSame(oldItem: Item, newItem: Item) =
            oldItem.item.id == newItem.item.id

        override fun areContentsTheSame(oldItem: Item, newItem: Item) =
            oldItem == newItem
    }

    fun interface Listener {
        fun onChecked(item: AddViewModel.ExtensionAssetResponse, isChecked: Boolean)
    }

    inner class ViewHolder(
        val binding: ItemExtensionAddBinding
    ) : ScrollAnimViewHolder(binding.root) {
        init {
            binding.extensionSwitch.setOnCheckedChangeListener { _, checked ->
                val item = runCatching { getItem(bindingAdapterPosition) }.getOrNull()
                if (item == null) return@setOnCheckedChangeListener
                listener.onChecked(item.item, checked)
            }
            binding.root.setOnClickListener {
                binding.extensionSwitch.isChecked = !binding.extensionSwitch.isChecked
            }
            binding.extensionSwitch.isClickable = false
            // [2026-12-21] TV: a focused row showed only a faint wash - see UiUtils.setTvRowRing.
            binding.root.setTvRowRing()
            // [2026-12-20] Phone: rows sit in ExtensionsAddListBottomSheet's shaded groups, which space them (2dp, 8dp
            // between groups); 16dp from the sheet's edges, as the other groups. The layout's 8dp margin stays for TV,
            // which shares item_extension_add.
            val context = binding.root.context
            if (!context.isTv()) binding.root.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                marginStart = 16.dpToPx(context)
                marginEnd = 16.dpToPx(context)
                topMargin = 0
                bottomMargin = 0
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        val binding = ItemExtensionAddBinding.inflate(inflater, parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val (item, isChecked, isInstalled) = getItem(position)
        val binding = holder.binding
        binding.extensionName.text = if (!isInstalled) item.name
        else binding.root.context.getString(R.string.extension_installed, item.name)
        binding.extensionSubtitle.text = item.subtitle ?: item.id
        binding.itemExtension.apply {
            item.iconUrl?.toImageHolder().loadAsCircle(this, R.drawable.ic_extension_32dp) {
                setImageDrawable(it)
            }
        }
        binding.extensionSwitch.isChecked = isChecked
        // [2026-12-06] An installed row is greyed out, has no checkbox, and can't be tapped or focused, so the TV D-pad
        // moves past it. Each value is set both ways because rows are recycled. AddViewModel.toggleItem also ignores
        // installed rows.
        binding.extensionSwitch.isVisible = !isInstalled
        binding.root.alpha = if (isInstalled) 0.5f else 1f
        binding.root.isEnabled = !isInstalled
        binding.root.isClickable = !isInstalled
        binding.root.isFocusable = !isInstalled
    }

    class Header(
        val listener: Listener
    ) : RecyclerView.Adapter<Header.ViewHolder>() {

        interface Listener {
            fun onClose()
            fun onSelectAllChanged(select: Boolean)
        }

        class ViewHolder(val binding: ItemExtensionAddHeaderBinding) :
            ScrollAnimViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            val binding = ItemExtensionAddHeaderBinding.inflate(inflater, parent, false)
            binding.toolBar.setNavigationOnClickListener { listener.onClose() }
            binding.selectAll.setOnCheckedChangeListener { _, isChecked ->
                listener.onSelectAllChanged(isChecked)
            }
            return ViewHolder(binding)
        }

        override fun getItemCount() = 1

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {}

    }

    class Footer(
        val listener: Listener
    ) : RecyclerView.Adapter<Footer.ViewHolder>() {

        fun interface Listener {
            fun onAdd()
        }

        class ViewHolder(val binding: ItemExtensionAddFooterBinding) :
            ScrollAnimViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            val binding = ItemExtensionAddFooterBinding.inflate(inflater, parent, false)
            return ViewHolder(binding)
        }

        override fun getItemCount() = 1

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.binding.root.setOnClickListener { listener.onAdd() }
        }

    }
}
