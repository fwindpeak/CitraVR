// Copyright Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv2 or any later version
// Refer to the license.txt file included.

package org.citra.citra_emu.features.smb

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import org.citra.citra_emu.R
import org.citra.citra_emu.databinding.CardSmbEntryBinding

sealed class SmbListItem {
    data class Server(val config: SmbServerConfig) : SmbListItem()
    data class Entry(val entry: SmbEntry) : SmbListItem()
}

class SmbAdapter(
    private val onServerClick: (SmbServerConfig) -> Unit,
    private val onServerEdit: (SmbServerConfig) -> Unit,
    private val onServerDelete: (SmbServerConfig) -> Unit,
    private val onEntryClick: (SmbEntry) -> Unit
) : ListAdapter<SmbListItem, SmbAdapter.ViewHolder>(DiffCallback()) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = CardSmbEntryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(private val binding: CardSmbEntryBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: SmbListItem) {
            val context = binding.root.context
            when (item) {
                is SmbListItem.Server -> {
                    val server = item.config
                    binding.imageIcon.setImageResource(R.drawable.ic_network)
                    binding.textTitle.text = server.name.ifBlank { server.host }
                    binding.textSubtitle.text = server.displayUrl
                    binding.buttonEdit.visibility = View.VISIBLE
                    binding.buttonDelete.visibility = View.VISIBLE
                    binding.root.setOnClickListener { onServerClick(server) }
                    binding.buttonEdit.setOnClickListener { onServerEdit(server) }
                    binding.buttonDelete.setOnClickListener { onServerDelete(server) }
                }

                is SmbListItem.Entry -> {
                    val entry = item.entry
                    binding.buttonEdit.visibility = View.GONE
                    binding.buttonDelete.visibility = View.GONE
                    binding.buttonEdit.setOnClickListener(null)
                    binding.buttonDelete.setOnClickListener(null)
                    binding.textTitle.text = entry.name

                    if (entry.isDirectory) {
                        binding.imageIcon.setImageResource(R.drawable.ic_folder)
                        binding.textSubtitle.text = context.getString(R.string.smb_type_folder)
                    } else if (entry.isCia) {
                        binding.imageIcon.setImageResource(R.drawable.ic_install)
                        val typeLabel = context.getString(
                            R.string.smb_type_cia,
                            entry.extension.uppercase()
                        )
                        binding.textSubtitle.text = "${entry.formattedSize} · $typeLabel"
                    } else {
                        binding.imageIcon.setImageResource(R.drawable.ic_arrow_forward)
                        val typeLabel = context.getString(
                            R.string.smb_type_rom,
                            entry.extension.uppercase()
                        )
                        binding.textSubtitle.text = "${entry.formattedSize} · $typeLabel"
                    }

                    binding.root.setOnClickListener { onEntryClick(entry) }
                }
            }
        }
    }

    private class DiffCallback : DiffUtil.ItemCallback<SmbListItem>() {
        override fun areItemsTheSame(oldItem: SmbListItem, newItem: SmbListItem): Boolean =
            when {
                oldItem is SmbListItem.Server && newItem is SmbListItem.Server ->
                    oldItem.config.id == newItem.config.id
                oldItem is SmbListItem.Entry && newItem is SmbListItem.Entry ->
                    oldItem.entry.relativePath == newItem.entry.relativePath
                else -> false
            }

        override fun areContentsTheSame(oldItem: SmbListItem, newItem: SmbListItem): Boolean =
            oldItem == newItem
    }
}
