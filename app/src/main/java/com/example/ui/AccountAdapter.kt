package com.example.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.model.AccountModel
import com.example.databinding.ItemAccountBinding

data class AccountRowItem(
    val account: AccountModel,
    val isActive: Boolean
)

class AccountAdapter(
    private val onSelect: (AccountModel) -> Unit,
    private val onRemove: (AccountModel) -> Unit
) : ListAdapter<AccountRowItem, AccountAdapter.AccountViewHolder>(DiffCallback) {

    fun submitAccounts(accounts: List<AccountModel>, activeAccountId: String?) {
        val rows = accounts.map { AccountRowItem(account = it, isActive = it.id == activeAccountId) }
        submitList(rows)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AccountViewHolder {
        val binding = ItemAccountBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return AccountViewHolder(binding)
    }

    override fun onBindViewHolder(holder: AccountViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class AccountViewHolder(
        private val binding: ItemAccountBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: AccountRowItem) {
            val account = item.account
            val ctx = binding.root.context
            binding.tvItemUsername.text = account.username
            binding.tvItemUuid.text = account.uuid
            binding.tvItemTypeBadge.text = if (account.isMicrosoft) "MICROSOFT" else "OFFLINE"
            binding.tvItemTypeBadge.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (account.isMicrosoft) R.color.emerald_primary else R.color.amber_snapshot
                )
            )
            binding.tvItemActive.visibility = if (item.isActive) View.VISIBLE else View.GONE
            binding.root.setOnClickListener { onSelect(account) }
            binding.btnItemDelete.setOnClickListener { onRemove(account) }
        }
    }

    companion object {
        private val DiffCallback = object : DiffUtil.ItemCallback<AccountRowItem>() {
            override fun areItemsTheSame(oldItem: AccountRowItem, newItem: AccountRowItem): Boolean =
                oldItem.account.id == newItem.account.id

            override fun areContentsTheSame(oldItem: AccountRowItem, newItem: AccountRowItem): Boolean =
                oldItem == newItem
        }
    }
}
