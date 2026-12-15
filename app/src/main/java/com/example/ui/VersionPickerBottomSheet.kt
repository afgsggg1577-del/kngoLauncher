package com.example.ui

import android.content.Context
import android.content.res.ColorStateList
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.R
import com.example.data.model.VersionCategory
import com.example.databinding.DialogVersionPickerBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.launch

/**
 * On-demand Minecraft version selector modal backed by `dialog_version_picker.xml`.
 * Keeps idle launcher RAM under 45MB by inflating the RecyclerView only while selecting a version.
 */
object VersionPickerBottomSheet {

    fun show(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        viewModel: LauncherViewModel,
        onInstallModloaderClick: (() -> Unit)? = null
    ) {
        val dialog = BottomSheetDialog(context)
        val binding = DialogVersionPickerBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(binding.root)

        val adapter = VersionAdapter(
            isInstalledCheck = { versionId -> viewModel.repository.isVersionInstalled(versionId) },
            onClick = { entry ->
                viewModel.selectVersion(entry)
                dialog.dismiss()
            }
        )
        adapter.setSelectedVersionId(viewModel.selectedVersion.value?.id)

        binding.recyclerPickerVersions.apply {
            layoutManager = LinearLayoutManager(context)
            this.adapter = adapter
            setHasFixedSize(true)
        }

        binding.btnPickerClose.setOnClickListener { dialog.dismiss() }
        binding.btnPickerRefresh.setOnClickListener { viewModel.loadManifest(forceRefresh = true) }
        binding.btnPickerRetry.setOnClickListener { viewModel.loadManifest(forceRefresh = true) }
        binding.btnPickerInstallModloader.setOnClickListener {
            dialog.dismiss()
            onInstallModloaderClick?.invoke()
        }

        binding.btnPickerAll.setOnClickListener { viewModel.setCategory(VersionCategory.ALL) }
        binding.btnPickerRelease.setOnClickListener { viewModel.setCategory(VersionCategory.RELEASE) }
        binding.btnPickerSnapshot.setOnClickListener { viewModel.setCategory(VersionCategory.SNAPSHOT) }
        binding.btnPickerBeta.setOnClickListener { viewModel.setCategory(VersionCategory.OLD_BETA) }
        binding.btnPickerAlpha.setOnClickListener { viewModel.setCategory(VersionCategory.OLD_ALPHA) }

        binding.etPickerSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                viewModel.setSearchQuery(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        val job = lifecycleOwner.lifecycleScope.launch {
            launch {
                viewModel.manifestState.collect { state ->
                    when (state) {
                        is ManifestUiState.Loading -> {
                            binding.progressPickerManifest.visibility = View.VISIBLE
                            binding.layoutPickerError.visibility = View.GONE
                        }

                        is ManifestUiState.Success -> {
                            binding.progressPickerManifest.visibility = View.GONE
                            binding.layoutPickerError.visibility = View.GONE
                            adapter.submitList(state.filteredVersions)
                        }

                        is ManifestUiState.Error -> {
                            binding.progressPickerManifest.visibility = View.GONE
                            binding.layoutPickerError.visibility = View.VISIBLE
                            binding.tvPickerError.text = "[${state.errorCode.code}] ${state.message}"
                        }
                    }
                }
            }
            launch {
                viewModel.selectedCategory.collect { category ->
                    val activeColor = ContextCompat.getColor(context, R.color.emerald_primary)
                    val activeBg = ContextCompat.getColor(context, R.color.emerald_tint)
                    val inactiveColor = ContextCompat.getColor(context, R.color.text_secondary)
                    val inactiveBg = ContextCompat.getColor(context, android.R.color.transparent)
                    val inactiveStroke = ContextCompat.getColor(context, R.color.bg_stroke)

                    val pairs = listOf(
                        binding.btnPickerAll to VersionCategory.ALL,
                        binding.btnPickerRelease to VersionCategory.RELEASE,
                        binding.btnPickerSnapshot to VersionCategory.SNAPSHOT,
                        binding.btnPickerBeta to VersionCategory.OLD_BETA,
                        binding.btnPickerAlpha to VersionCategory.OLD_ALPHA
                    )
                    pairs.forEach { (btn, cat) ->
                        val isSelected = cat == category
                        btn.setTextColor(if (isSelected) activeColor else inactiveColor)
                        btn.backgroundTintList = ColorStateList.valueOf(if (isSelected) activeBg else inactiveBg)
                        btn.strokeColor = ColorStateList.valueOf(if (isSelected) activeColor else inactiveStroke)
                    }
                }
            }
            launch {
                viewModel.selectedVersion.collect { entry ->
                    adapter.setSelectedVersionId(entry?.id)
                }
            }
        }

        dialog.setOnDismissListener {
            viewModel.setSearchQuery("")
            job.cancel()
        }
        dialog.show()
    }
}
