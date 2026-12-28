// Copyright Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv2 or any later version
// Refer to the license.txt file included.

package org.citra.citra_emu.features.smb

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.findNavController
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.transition.MaterialSharedAxis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.citra.citra_emu.CitraApplication
import org.citra.citra_emu.R
import org.citra.citra_emu.databinding.DialogSmbServerBinding
import org.citra.citra_emu.databinding.FragmentSmbBrowserBinding
import org.citra.citra_emu.utils.CiaInstallWorker
import org.citra.citra_emu.utils.GameHelper
import org.citra.citra_emu.utils.Log
import org.citra.citra_emu.viewmodel.GamesViewModel
import org.citra.citra_emu.viewmodel.HomeViewModel

class SmbBrowserFragment : Fragment() {
    private var _binding: FragmentSmbBrowserBinding? = null
    private val binding get() = _binding!!

    private val homeViewModel: HomeViewModel by activityViewModels()
    private val gamesViewModel: GamesViewModel by activityViewModels()

    private lateinit var adapter: SmbAdapter
    private var activeServer: SmbServerConfig? = null
    private var currentPath: String = ""
    private var pendingDownloadEntry: SmbEntry? = null
    private var loadJob: Job? = null

    private val pickGamesDirectory =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) {
                pendingDownloadEntry = null
                return@registerForActivityResult
            }
            requireContext().contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            PreferenceManager.getDefaultSharedPreferences(CitraApplication.appContext)
                .edit()
                .putString(GameHelper.KEY_GAME_PATH, uri.toString())
                .apply()
            homeViewModel.setGamesDir(requireActivity(), uri.path.orEmpty())
            val entry = pendingDownloadEntry
            pendingDownloadEntry = null
            if (entry != null && activeServer != null) {
                enqueueDownload(activeServer!!, entry, SmbDownloadWorker.MODE_SAVE_TO_GAMES)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enterTransition = MaterialSharedAxis(MaterialSharedAxis.X, true)
        returnTransition = MaterialSharedAxis(MaterialSharedAxis.X, false)
        reenterTransition = MaterialSharedAxis(MaterialSharedAxis.X, false)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSmbBrowserBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        homeViewModel.setNavigationVisibility(visible = false, animated = true)
        homeViewModel.setStatusBarShadeVisibility(visible = false)

        adapter = SmbAdapter(
            onServerClick = { connectToServer(it) },
            onServerEdit = { showServerDialog(it) },
            onServerDelete = { confirmDeleteServer(it) },
            onEntryClick = { handleEntryClick(it) }
        )

        binding.listSmb.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = this@SmbBrowserFragment.adapter
        }

        binding.toolbarSmb.setNavigationOnClickListener {
            handleBackNavigation()
        }

        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleBackNavigation()
                }
            }
        )

        binding.toolbarSmb.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_smb_refresh) {
                refreshCurrentView()
                true
            } else {
                false
            }
        }

        binding.swipeRefreshSmb.setOnRefreshListener {
            refreshCurrentView()
        }

        binding.buttonAddServer.setOnClickListener {
            showServerDialog(null)
        }

        binding.buttonCancelTransfer.setOnClickListener {
            WorkManager.getInstance(requireContext().applicationContext)
                .cancelUniqueWork(SmbDownloadWorker.UNIQUE_WORK_NAME)
        }

        observeTransferProgress()
        setInsets()
        showServerList()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun handleBackNavigation() {
        val server = activeServer
        if (server == null) {
            binding.root.findNavController().popBackStack()
            return
        }
        val cleanCurrent = SmbClientHelper.normalizeRemotePath(currentPath)
        if (cleanCurrent.isEmpty()) {
            showServerList()
        } else {
            val parent = SmbClientHelper.parentRemotePath(cleanCurrent)
            loadDirectory(server, parent)
        }
    }

    private fun refreshCurrentView() {
        val server = activeServer
        if (server == null) {
            showServerList()
        } else {
            loadDirectory(server, currentPath)
        }
    }

    private fun showServerList() {
        loadJob?.cancel()
        loadJob = null
        activeServer = null
        currentPath = ""
        binding.toolbarSmb.title = getString(R.string.smb_browser_title)
        binding.buttonAddServer.visibility = View.VISIBLE
        binding.swipeRefreshSmb.isRefreshing = false

        val servers = SmbServerStore.load(requireContext())
        adapter.submitList(servers.map { SmbListItem.Server(it) })
        binding.textSmbEmpty.text = getString(R.string.smb_no_servers)
        binding.textSmbEmpty.visibility = if (servers.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun connectToServer(server: SmbServerConfig) {
        activeServer = server
        val configuredPath = server.initialPath.trim().ifEmpty {
            SmbServerConfig.DEFAULT_INITIAL_PATH
        }
        val startPath = SmbClientHelper.normalizeRemotePath(configuredPath)
        loadDirectory(server, startPath, isInitialConnect = true)
    }

    private fun loadDirectory(
        server: SmbServerConfig,
        relativePath: String,
        isInitialConnect: Boolean = false
    ) {
        var targetPath = SmbClientHelper.normalizeRemotePath(relativePath)
        loadJob?.cancel()
        binding.buttonAddServer.visibility = View.GONE
        binding.swipeRefreshSmb.isRefreshing = true
        binding.textSmbEmpty.visibility = View.GONE

        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    targetPath to SmbClientHelper.listDirectory(server, targetPath)
                }.recoverCatching { err ->
                    val isNotFound = err is com.hierynomus.mssmb2.SMBApiException && (
                        err.status == com.hierynomus.mserref.NtStatus.STATUS_OBJECT_PATH_NOT_FOUND ||
                            err.status == com.hierynomus.mserref.NtStatus.STATUS_OBJECT_NAME_NOT_FOUND
                        )
                    if (isInitialConnect && isNotFound) {
                        val shareName = server.share.trim().trim('/', '\\')
                        val stripped = if (
                            shareName.isNotEmpty() &&
                            targetPath.startsWith("$shareName\\", ignoreCase = true)
                        ) {
                            targetPath.substring(shareName.length + 1)
                        } else {
                            ""
                        }
                        if (stripped.isNotEmpty()) {
                            return@recoverCatching stripped to SmbClientHelper.listDirectory(server, stripped)
                        }
                    }
                    throw err
                }
            }
            if (_binding == null) return@launch
            binding.swipeRefreshSmb.isRefreshing = false

            outcome.onSuccess { (resolvedPath, entries) ->
                targetPath = resolvedPath
                currentPath = resolvedPath
                val displayTitle = if (resolvedPath.isEmpty()) {
                    "${server.name.ifBlank { server.host }}/${server.share}"
                } else {
                    "/${resolvedPath.replace('\\', '/')}"
                }
                binding.toolbarSmb.title = displayTitle
                adapter.submitList(entries.map { SmbListItem.Entry(it) })
                binding.textSmbEmpty.text = getString(R.string.smb_empty_folder)
                binding.textSmbEmpty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
            }.onFailure { error ->
                if (error is CancellationException) return@onFailure
                val detail = "${error.javaClass.simpleName}: ${error.message ?: "unknown error"}"
                Log.error(
                    "[SMB] Failed to list ${server.displayUrl} path='$targetPath': $detail"
                )
                android.util.Log.e(
                    "SmbBrowser",
                    "Failed to list ${server.displayUrl} path='$targetPath'",
                    error
                )
                val pathDisplay = if (targetPath.isEmpty()) "/" else "/${targetPath.replace('\\', '/')}"
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.smb_error_connect_title)
                    .setMessage("${server.displayUrl}\nPath: $pathDisplay\n\n$detail")
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
                if (adapter.currentList.all { it is SmbListItem.Server }) {
                    showServerList()
                }
            }
        }
    }

    private fun handleEntryClick(entry: SmbEntry) {
        val server = activeServer ?: return
        if (entry.isDirectory) {
            loadDirectory(server, entry.relativePath)
            return
        }

        if (entry.isCia) {
            val options = arrayOf(
                getString(R.string.smb_action_install_cia),
                getString(R.string.smb_action_save_to_games)
            )
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("${entry.name} (${entry.formattedSize})")
                .setItems(options) { _, which ->
                    if (which == 0) {
                        enqueueDownload(server, entry, SmbDownloadWorker.MODE_INSTALL_CIA)
                    } else {
                        ensureGamesFolderThenDownload(server, entry)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } else {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.smb_install_title)
                .setMessage(
                    getString(R.string.smb_confirm_download_rom, entry.name, entry.formattedSize)
                )
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    ensureGamesFolderThenDownload(server, entry)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun ensureGamesFolderThenDownload(server: SmbServerConfig, entry: SmbEntry) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
        val gamesPath = prefs.getString(GameHelper.KEY_GAME_PATH, "").orEmpty()
        if (gamesPath.isBlank()) {
            Toast.makeText(requireContext(), R.string.smb_error_no_games_folder, Toast.LENGTH_LONG)
                .show()
            pendingDownloadEntry = entry
            pickGamesDirectory.launch(null)
            return
        }
        enqueueDownload(server, entry, SmbDownloadWorker.MODE_SAVE_TO_GAMES)
    }

    private fun enqueueDownload(server: SmbServerConfig, entry: SmbEntry, mode: String) {
        val workManager = WorkManager.getInstance(requireContext().applicationContext)
        val downloadRequest = OneTimeWorkRequest.Builder(SmbDownloadWorker::class.java)
            .setInputData(
                Data.Builder()
                    .putString(SmbDownloadWorker.KEY_SERVER_ID, server.id)
                    .putString(SmbDownloadWorker.KEY_REMOTE_PATH, entry.relativePath)
                    .putString(SmbDownloadWorker.KEY_REMOTE_NAME, entry.name)
                    .putLong(SmbDownloadWorker.KEY_REMOTE_SIZE, entry.sizeBytes)
                    .putString(SmbDownloadWorker.KEY_MODE, mode)
                    .build()
            )
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()

        if (mode == SmbDownloadWorker.MODE_INSTALL_CIA) {
            val installRequest = OneTimeWorkRequest.Builder(CiaInstallWorker::class.java)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            workManager
                .beginUniqueWork(
                    SmbDownloadWorker.UNIQUE_WORK_NAME,
                    ExistingWorkPolicy.APPEND_OR_REPLACE,
                    downloadRequest
                )
                .then(installRequest)
                .enqueue()
        } else {
            workManager.enqueueUniqueWork(
                SmbDownloadWorker.UNIQUE_WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                downloadRequest
            )
        }
    }

    private fun observeTransferProgress() {
        val workManager = WorkManager.getInstance(requireContext().applicationContext)
        workManager.getWorkInfosForUniqueWorkLiveData(SmbDownloadWorker.UNIQUE_WORK_NAME)
            .observe(viewLifecycleOwner) { infos ->
                if (_binding == null) return@observe
                val active = infos.firstOrNull {
                    it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED
                }
                if (active == null) {
                    binding.cardTransferProgress.visibility = View.GONE
                    return@observe
                }

                binding.cardTransferProgress.visibility = View.VISIBLE
                val stage = active.progress.getString(SmbDownloadWorker.KEY_PROGRESS_STAGE)
                val filename = active.progress.getString(SmbDownloadWorker.KEY_PROGRESS_FILE).orEmpty()
                val percent = active.progress.getInt(SmbDownloadWorker.KEY_PROGRESS_PERCENT, 0)
                val bytesRead = active.progress.getLong(SmbDownloadWorker.KEY_PROGRESS_BYTES, 0L)
                val totalBytes = active.progress.getLong(SmbDownloadWorker.KEY_PROGRESS_TOTAL, 0L)

                if (stage == SmbDownloadWorker.STAGE_INSTALLING) {
                    binding.textTransferTitle.text = getString(R.string.smb_installing_title, filename)
                    val pct = if (totalBytes > 0L) {
                        ((bytesRead.toDouble() / totalBytes.toDouble()) * 100.0).toInt()
                            .coerceIn(0, 100)
                    } else {
                        0
                    }
                    binding.textTransferDetail.text = "$pct%"
                    binding.progressTransfer.isIndeterminate = totalBytes <= 0L
                    binding.progressTransfer.progress = percent
                } else {
                    binding.textTransferTitle.text = if (filename.isNotEmpty()) {
                        getString(R.string.smb_downloading_title, filename)
                    } else {
                        getString(R.string.smb_install_title)
                    }
                    binding.textTransferDetail.text =
                        SmbDownloadWorker.formatProgressText(bytesRead, totalBytes)
                    binding.progressTransfer.isIndeterminate = totalBytes <= 0L
                    binding.progressTransfer.progress = percent
                }
            }
    }

    private fun showServerDialog(existing: SmbServerConfig?) {
        val dialogBinding = DialogSmbServerBinding.inflate(layoutInflater)
        if (existing != null) {
            dialogBinding.inputSmbName.setText(existing.name)
            dialogBinding.inputSmbHost.setText(existing.host)
            dialogBinding.inputSmbPort.setText(existing.port.toString())
            dialogBinding.inputSmbShare.setText(existing.share)
            dialogBinding.inputSmbPath.setText(
                existing.initialPath.ifBlank { SmbServerConfig.DEFAULT_INITIAL_PATH }
            )
            dialogBinding.switchSmbGuest.isChecked = existing.guest
            dialogBinding.inputSmbUsername.setText(existing.username)
            dialogBinding.inputSmbPassword.setText(existing.password)
            dialogBinding.inputSmbDomain.setText(existing.domain)
        } else {
            dialogBinding.inputSmbPath.setText(SmbServerConfig.DEFAULT_INITIAL_PATH)
        }

        fun updateAuthFields(isGuest: Boolean) {
            val visibility = if (isGuest) View.GONE else View.VISIBLE
            dialogBinding.layoutSmbUsername.visibility = visibility
            dialogBinding.layoutSmbPassword.visibility = visibility
            dialogBinding.layoutSmbDomain.visibility = visibility
        }
        updateAuthFields(dialogBinding.switchSmbGuest.isChecked)
        dialogBinding.switchSmbGuest.setOnCheckedChangeListener { _, isChecked ->
            updateAuthFields(isChecked)
        }

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (existing == null) R.string.smb_add_server else R.string.smb_edit_server)
            .setView(dialogBinding.root)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val host = dialogBinding.inputSmbHost.text?.toString()?.trim().orEmpty()
                val share = dialogBinding.inputSmbShare.text?.toString()?.trim()?.trim('/', '\\')
                    .orEmpty()
                val portText = dialogBinding.inputSmbPort.text?.toString()?.trim().orEmpty()
                val port = portText.toIntOrNull() ?: SmbServerConfig.DEFAULT_PORT

                if (host.isEmpty() || share.isEmpty() || port !in 1..65535) {
                    Toast.makeText(
                        requireContext(),
                        R.string.smb_error_invalid_server,
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }

                val isGuest = dialogBinding.switchSmbGuest.isChecked
                val config = SmbServerConfig(
                    id = existing?.id ?: java.util.UUID.randomUUID().toString(),
                    name = dialogBinding.inputSmbName.text?.toString()?.trim().orEmpty(),
                    host = host,
                    port = port,
                    share = share,
                    initialPath = dialogBinding.inputSmbPath.text?.toString()?.trim().orEmpty(),
                    guest = isGuest,
                    username = if (isGuest) {
                        ""
                    } else {
                        dialogBinding.inputSmbUsername.text?.toString()?.trim().orEmpty()
                    },
                    password = if (isGuest) {
                        ""
                    } else {
                        dialogBinding.inputSmbPassword.text?.toString().orEmpty()
                    },
                    domain = if (isGuest) {
                        ""
                    } else {
                        dialogBinding.inputSmbDomain.text?.toString()?.trim().orEmpty()
                    }
                )
                SmbServerStore.upsert(requireContext(), config)
                showServerList()
                dialog.dismiss()
            }
        }

        dialog.show()
    }

    private fun confirmDeleteServer(server: SmbServerConfig) {
        val label = server.name.ifBlank { server.displayUrl }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.smb_delete_server_title)
            .setMessage(getString(R.string.smb_delete_server_message, label))
            .setPositiveButton(R.string.delete) { _, _ ->
                SmbServerStore.delete(requireContext(), server.id)
                showServerList()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun setInsets() = ViewCompat.setOnApplyWindowInsetsListener(
        binding.root
    ) { _: View, windowInsets: WindowInsetsCompat ->
        val barInsets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
        val cutoutInsets = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
        val leftInsets = barInsets.left + cutoutInsets.left
        val rightInsets = barInsets.right + cutoutInsets.right

        val mlpToolbar = binding.toolbarSmb.layoutParams as ViewGroup.MarginLayoutParams
        mlpToolbar.leftMargin = leftInsets
        mlpToolbar.rightMargin = rightInsets
        binding.toolbarSmb.layoutParams = mlpToolbar

        val mlpList = binding.swipeRefreshSmb.layoutParams as ViewGroup.MarginLayoutParams
        mlpList.leftMargin = leftInsets
        mlpList.rightMargin = rightInsets
        binding.swipeRefreshSmb.layoutParams = mlpList

        val fabSpacing = resources.getDimensionPixelSize(R.dimen.spacing_fab)
        val mlpFab = binding.buttonAddServer.layoutParams as ViewGroup.MarginLayoutParams
        mlpFab.leftMargin = leftInsets + fabSpacing
        mlpFab.rightMargin = rightInsets + fabSpacing
        mlpFab.bottomMargin = barInsets.bottom + fabSpacing
        binding.buttonAddServer.layoutParams = mlpFab

        binding.listSmb.updatePadding(
            bottom = barInsets.bottom +
                resources.getDimensionPixelSize(R.dimen.spacing_bottom_list_fab)
        )

        windowInsets
    }
}
