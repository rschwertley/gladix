package dev.brahmkshatriya.echo.ui.extensions

import android.annotation.SuppressLint
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.common.models.ImportType
import dev.brahmkshatriya.echo.databinding.DialogExtensionInstallerBinding
import dev.brahmkshatriya.echo.common.models.Message
import dev.brahmkshatriya.echo.extensions.exceptions.ExtensionLoaderException
import dev.brahmkshatriya.echo.extensions.exceptions.NotAnExtensionException
import dev.brahmkshatriya.echo.extensions.repo.ExtensionParser.Companion.PACKAGE_FLAGS
import dev.brahmkshatriya.echo.ui.extensions.ExtensionInfoPreference.Companion.getType
import dev.brahmkshatriya.echo.utils.image.ImageUtils.loadAsCircle
import dev.brahmkshatriya.echo.utils.ui.AutoClearedValue.Companion.autoCleared
import dev.brahmkshatriya.echo.utils.ui.TvSheetFocus.firstFocusable
import dev.brahmkshatriya.echo.utils.ui.TvSheetFocus.openTvSheetOn
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import java.io.File

class ExtensionInstallerBottomSheet : BottomSheetDialogFragment() {

    companion object {
        fun newInstance(
            file: File,
            byItself: Boolean,
        ) = ExtensionInstallerBottomSheet().apply {
            arguments = Bundle().apply {
                putString("file", file.absolutePath)
                putBoolean("byItself", byItself)
            }
        }

        fun Context.createLinksDialog(
            file: File, links: List<String>
        ): AlertDialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.allow_opening_links))
            .setMessage(
                links.joinToString("\n") + "\n" + getString(R.string.open_links_instruction)
            )
            .setPositiveButton(getString(R.string.okay)) { dialog, _ ->
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                val packageName = packageManager
                    .getPackageArchiveInfo(file.absolutePath, PACKAGE_FLAGS)?.packageName
                intent.setData("package:$packageName".toUri())
                startActivity(intent)
                dialog.dismiss()
            }
            .setNegativeButton(getString(R.string.cancel)) { dialog, _ -> dialog.dismiss() }
            .show()
    }

    private var binding by autoCleared<DialogExtensionInstallerBinding>()
    private val viewModel by activityViewModel<ExtensionsViewModel>()

    private val args by lazy { requireArguments() }
    private val file by lazy { File(args.getString("file")!!) }
    private val supportedLinks by lazy {
        runCatching { ApkLinkParser.getSupportedLinks(file) }.getOrNull().orEmpty()
    }
    private val metadata by lazy {
        runCatching { viewModel.extensionLoader.parser.parseManifest(file, ImportType.File) }
    }

    override fun onCreateView(inflater: LayoutInflater, parent: ViewGroup?, state: Bundle?): View {
        binding = DialogExtensionInstallerBinding.inflate(inflater, parent, false)
        return binding.root
    }

    private var install = false
    private var installAsApk = false

    @SuppressLint("SetTextI18n")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.topAppBar.setNavigationOnClickListener { dismiss() }
        // Every manual install reaches this sheet through installPromptFlow: the file picker and a link download
        // (installWithPrompt), open-with (ExtensionOpenerActivity -> FragmentUtils.onIntent's "file" branch ->
        // installWithPrompt), phone and TV alike (MainActivity always calls configureExtensionsUpdater). A file that
        // is not an extension is a user mistake: a message, no report. Anything else still reports.
        val metadata = metadata.getOrElse {
            lifecycleScope.launch {
                if (it is NotAnExtensionException) viewModel.app.messageFlow.emit(
                    Message(getString(R.string.not_a_valid_extension_file))
                ) else viewModel.app.throwFlow.emit(
                    ExtensionLoaderException("ExtensionInstaller", file.toString(), it)
                )
            }
            dismiss()
            return
        }

        binding.extensionTitle.text = metadata.name
        metadata.icon
            .loadAsCircle(binding.extensionIcon, R.drawable.ic_extension_32dp) {
                binding.extensionIcon.setImageDrawable(it)
            }
        // THIS SHEET IS SHARED, so the label has to be resolved here rather than passed in. installPromptFlow
        // has two emitters and they mean different things: updateExt (ExtensionsViewModel:196) only ever
        // fires for something already installed - it is the auto-update prompt - while installWithPrompt
        // (:213) is the manual add path (file picker, share intent, the Add sheet) and is usually a fresh
        // install. Hardcoding either label is wrong for the other caller.
        // all.value rather than a suspending lookup: getExtension() does first { it.isNotEmpty() } and would
        // hang the sheet if the list were empty. `all` is a started StateFlow by this point (ExtensionsViewModel
        // collects it for manageExtListFlow), and AddViewModel:97 already reads it exactly this way to work
        // out which extensions are installed.
        val installed = viewModel.extensionLoader.all.value.find { it.id == metadata.id }
        // Showing both versions is what makes a REPLACEMENT legible - the sheet previously showed only the
        // incoming version, so an update was indistinguishable from a first install. It also covers the
        // same-or-older case a manual re-pick can produce without needing a third label: "Update" with
        // "vb4c9ec7 -> vb4c9ec7" reads correctly as "nothing new", which a bare "Update" would not.
        binding.extensionDetails.text = installed
            ?.let { "${it.metadata.version} → ${metadata.version}" }
            ?: metadata.version
        binding.installButton.setText(if (installed != null) R.string.update else R.string.install)

        val byAuthor = getString(R.string.by_x, metadata.author)
        val type = getType(metadata.type)
        val typeString = getString(R.string.x_extension, getString(type))
        binding.extensionDescription.text = "$typeString\n\n${metadata.description}\n\n$byAuthor"

        val isSupported = supportedLinks.isNotEmpty()
        binding.installationTypeTitle.isVisible = isSupported
        binding.installationTypeGroup.isVisible = isSupported
        binding.installationTypeSummary.isVisible = isSupported
        binding.installationTypeLinks.isVisible = isSupported
        binding.installationTypeWarning.isVisible = false

        // An update prompt that opened by itself stays on the X (ExtensionsViewModel.InstallPrompt).
        if (!args.getBoolean("byItself"))
            openTvSheetOn { if (isSupported) binding.installationTypeGroup.firstFocusable() else binding.installButton }

        installAsApk = isSupported
        if (isSupported) {
            binding.installationTypeLinks.text = supportedLinks.joinToString("\n")
            binding.installationTypeGroup.addOnButtonCheckedListener { group, _, _ ->
                installAsApk = group.checkedButtonId == R.id.appInstall
                binding.installationTypeWarning.isVisible = !installAsApk
            }
        }

        binding.installButton.setOnClickListener {
            install = true
            dismiss()
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        val id = metadata.getOrNull()?.id
        val type = if (installAsApk) ImportType.App else ImportType.File
        viewModel.promptDismissed(file, install, type, id ?: "", supportedLinks)
    }
}