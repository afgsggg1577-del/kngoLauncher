package com.example.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.ErrorCode
import com.example.ErrorDialogManager
import com.example.databinding.DialogAccountsBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Minimalist XML BottomSheetDialog backed by `dialog_accounts.xml`.
 * Zero WebView overhead: opens external Chrome Custom Tabs for Microsoft Device Code login.
 */
object AccountsBottomSheet {

    fun show(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        viewModel: LauncherViewModel,
        onChangeOfflineSkinClick: (() -> Unit)? = null
    ) {
        val dialog = BottomSheetDialog(context)
        val binding = DialogAccountsBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(binding.root)

        val adapter = AccountAdapter(
            onSelect = { account ->
                viewModel.switchAccount(account.id)
                Toast.makeText(context, "Switched to ${account.username}", Toast.LENGTH_SHORT).show()
            },
            onRemove = { account ->
                viewModel.removeAccount(account.id)
            }
        )
        binding.rvSavedAccounts.apply {
            layoutManager = LinearLayoutManager(context)
            this.adapter = adapter
        }

        binding.btnCloseAccountsDialog.setOnClickListener { dialog.dismiss() }

        binding.btnChangeOfflineSkin.setOnClickListener {
            dialog.dismiss()
            onChangeOfflineSkinClick?.invoke()
        }

        binding.btnDialogAddOffline.setOnClickListener {
            val rawName = binding.etDialogOfflineUsername.text?.toString().orEmpty()
            viewModel.activateOfflineProfile(rawName)
                .onSuccess {
                    binding.etDialogOfflineUsername.setText("")
                    Toast.makeText(context, "Added offline profile '${it.username}'", Toast.LENGTH_SHORT).show()
                }
                .onFailure { err ->
                    ErrorDialogManager.showError(
                        context = context,
                        errorCode = ErrorCode.ERR_301,
                        title = "Offline Profile Error",
                        throwableOrMessage = err
                    )
                }
        }

        binding.btnDialogStartMsAuth.setOnClickListener {
            viewModel.startMicrosoftDeviceCodeLogin(autoPoll = false)
        }

        val job = lifecycleOwner.lifecycleScope.launch {
            launch {
                combine(viewModel.savedAccounts, viewModel.account) { list, active ->
                    list to active
                }.collect { (list, active) ->
                    adapter.submitAccounts(list, active.id)
                    binding.btnChangeOfflineSkin.visibility =
                        if (!active.isMicrosoft) View.VISIBLE else View.GONE

                    val skinFile = com.example.engine.OfflineSkinManager.skinFile(context)
                    val headBmp = if (!active.isMicrosoft && skinFile.exists()) {
                        com.example.engine.OfflineSkinManager.extractCrispHeadBitmap(skinFile)
                    } else {
                        null
                    }
                    if (headBmp != null) {
                        binding.ivAccountSheetHead.setImageBitmap(headBmp)
                    } else {
                        binding.ivAccountSheetHead.setImageResource(com.example.R.drawable.ic_skin_head)
                    }
                }
            }
            launch {
                viewModel.msAuthState.collect { authState ->
                    when (authState) {
                        is MsAuthUiState.Idle -> {
                            binding.layoutDialogDeviceCode.visibility = View.GONE
                            binding.tvDialogMsStatus.visibility = View.GONE
                        }
                        is MsAuthUiState.RequestingCode -> {
                            binding.tvDialogMsStatus.visibility = View.VISIBLE
                            binding.tvDialogMsStatus.text = "Requesting Microsoft device code…"
                        }
                        is MsAuthUiState.WaitingForUser -> {
                            binding.layoutDialogDeviceCode.visibility = View.VISIBLE
                            binding.tvDialogUserCode.text = authState.prompt.userCode
                            binding.tvDialogMsStatus.visibility = View.VISIBLE
                            binding.tvDialogMsStatus.text = "Tap Copy & Open Browser, sign in, then wait or tap Verify."
                            binding.btnDialogCopyAndOpen.setOnClickListener {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                if (clipboard != null) {
                                    clipboard.setPrimaryClip(
                                        ClipData.newPlainText("Microsoft Device Code", authState.prompt.userCode)
                                    )
                                    Toast.makeText(context, "Code ${authState.prompt.userCode} copied!", Toast.LENGTH_SHORT).show()
                                }
                                openExternalBrowser(context, authState.prompt.verificationUri)
                                viewModel.beginBackgroundPoll(authState.prompt)
                            }
                            binding.btnDialogVerifyMs.setOnClickListener {
                                viewModel.completeMicrosoftDeviceCodeLogin(authState.prompt.deviceCode)
                            }
                        }
                        is MsAuthUiState.Verifying -> {
                            binding.tvDialogMsStatus.visibility = View.VISIBLE
                            binding.tvDialogMsStatus.text = "Exchanging Xbox Live → XSTS → Minecraft profile…"
                        }
                        is MsAuthUiState.Authenticated -> {
                            binding.layoutDialogDeviceCode.visibility = View.GONE
                            binding.tvDialogMsStatus.visibility = View.VISIBLE
                            binding.tvDialogMsStatus.text = "Signed in as ${authState.profile.username}"
                        }
                        is MsAuthUiState.Failed -> {
                            binding.tvDialogMsStatus.visibility = View.VISIBLE
                            binding.tvDialogMsStatus.text = "[${authState.errorCode.code}] ${authState.error}"
                        }
                    }
                }
            }
        }

        dialog.setOnDismissListener { job.cancel() }
        dialog.show()
    }

    private fun openExternalBrowser(context: Context, url: String) {
        runCatching {
            CustomTabsIntent.Builder().build().launchUrl(context, Uri.parse(url))
        }.onFailure {
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        }
    }
}
