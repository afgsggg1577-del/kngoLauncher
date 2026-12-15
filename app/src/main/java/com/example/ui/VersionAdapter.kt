package com.example.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.model.JvmRuntime
import com.example.data.model.VersionCategory
import com.example.data.model.VersionEntry
import com.example.databinding.ItemVersionBinding

class VersionAdapter(
    private val isInstalledCheck: (String) -> Boolean,
    private val onClick: (VersionEntry) -> Unit
) : ListAdapter<VersionEntry, VersionAdapter.VersionViewHolder>(DiffCallback) {

    private var selectedVersionId: String? = null

    fun setSelectedVersionId(versionId: String?) {
        val previous = selectedVersionId
        selectedVersionId = versionId
        currentList.forEachIndexed { index, entry ->
            if (entry.id == previous || entry.id == versionId) {
                notifyItemChanged(index)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VersionViewHolder {
        val binding = ItemVersionBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VersionViewHolder(binding)
    }

    override fun onBindViewHolder(holder: VersionViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class VersionViewHolder(
        private val binding: ItemVersionBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(entry: VersionEntry) {
            val ctx = binding.root.context
            binding.tvVersionId.text = entry.id
            val modloaderTag = entry.modloaderTag
            binding.tvCategoryBadge.text = modloaderTag ?: entry.category.displayLabel.uppercase()
            binding.tvVersionMeta.text = if (modloaderTag != null) {
                "$modloaderTag Profile • ${entry.shortReleaseDate}"
            } else {
                "Released ${entry.shortReleaseDate}"
            }

            val requiredJava = com.example.engine.JavaRuntimeManager.getRequiredJavaVersion(entry.id, null)
            binding.tvRuntimeBadge.text = "JRE $requiredJava"

            val badgeColor = when (modloaderTag) {
                "FABRIC" -> R.color.emerald_primary
                "FORGE" -> R.color.amber_snapshot
                else -> when (entry.category) {
                    VersionCategory.RELEASE -> R.color.emerald_primary
                    VersionCategory.SNAPSHOT -> R.color.amber_snapshot
                    VersionCategory.OLD_BETA, VersionCategory.OLD_ALPHA -> R.color.blue_legacy
                    VersionCategory.ALL -> R.color.text_secondary
                }
            }
            binding.tvCategoryBadge.setBackgroundResource(
                if (modloaderTag == "FABRIC") R.drawable.bg_pill_emerald else R.drawable.bg_pill_neutral
            )
            binding.tvCategoryBadge.setTextColor(ContextCompat.getColor(ctx, badgeColor))

            val isSelected = entry.id == selectedVersionId
            val isInstalled = isInstalledCheck(entry.id)
            binding.tvInstalledState.text = when {
                isSelected && isInstalled -> "SELECTED • READY"
                isSelected -> "SELECTED"
                isInstalled -> "READY"
                else -> ""
            }
            binding.rowRoot.setBackgroundResource(
                if (isSelected) R.drawable.bg_card_selected else R.drawable.bg_card_surface
            )
            binding.root.setOnClickListener { onClick(entry) }
        }
    }

    companion object {
        private val DiffCallback = object : DiffUtil.ItemCallback<VersionEntry>() {
            override fun areItemsTheSame(oldItem: VersionEntry, newItem: VersionEntry): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: VersionEntry, newItem: VersionEntry): Boolean =
                oldItem == newItem
        }
    }
}
