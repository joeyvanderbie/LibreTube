package com.github.libretube.ui.dialogs

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.fragment.app.DialogFragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.libretube.R
import com.github.libretube.databinding.DialogPlayerActionsBinding
import com.github.libretube.databinding.NavOptionsItemBinding
import com.github.libretube.enums.PlayerAction
import com.github.libretube.extensions.setOnDraggedListener
import com.github.libretube.helpers.PlayerActionLayout
import com.github.libretube.helpers.PlayerActionsHelper
import com.github.libretube.ui.viewholders.NavBarOptionsViewHolder
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Lets the user choose which player actions are shown as icons in the player bar
 * (checked) and which ones in the options menu (unchecked), and in which order.
 */
class PlayerActionsDialog : DialogFragment() {
    private data class Item(val action: PlayerAction, var inBar: Boolean)

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val binding = DialogPlayerActionsBinding.inflate(layoutInflater)
        val layout = PlayerActionsHelper.getLayout()
        val items = (layout.bar.map { Item(it, true) } + layout.menu.map { Item(it, false) })
            .toMutableList()
        val adapter = ItemsAdapter(items)

        binding.optionsRecycler.layoutManager = LinearLayoutManager(context)
        binding.optionsRecycler.adapter = adapter
        binding.optionsRecycler.setOnDraggedListener { from, to ->
            val item = items.removeAt(from)
            items.add(to, item)
            adapter.notifyItemMoved(from, to)
        }

        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.player_actions)
            .setView(binding.root)
            .setPositiveButton(R.string.okay) { _, _ ->
                PlayerActionsHelper.setLayout(
                    PlayerActionLayout(
                        bar = items.filter { it.inBar }.map { it.action },
                        menu = items.filterNot { it.inBar }.map { it.action }
                    )
                )
            }
            .setNeutralButton(R.string.reset) { _, _ ->
                PlayerActionsHelper.resetLayout()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private class ItemsAdapter(
        private val items: List<Item>
    ) : RecyclerView.Adapter<NavBarOptionsViewHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): NavBarOptionsViewHolder {
            val binding = NavOptionsItemBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return NavBarOptionsViewHolder(binding)
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: NavBarOptionsViewHolder, position: Int) {
            val item = items[position]
            holder.binding.apply {
                home.setImageResource(item.action.icon)
                home.isClickable = false
                title.setText(item.action.title)
                checkbox.isChecked = item.inBar
                root.setOnClickListener {
                    item.inBar = !item.inBar
                    checkbox.isChecked = item.inBar
                }
                checkbox.setOnClickListener {
                    item.inBar = checkbox.isChecked
                }
            }
        }
    }
}
