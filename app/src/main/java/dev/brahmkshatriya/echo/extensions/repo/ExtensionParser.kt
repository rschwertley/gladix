package dev.brahmkshatriya.echo.extensions.repo

import android.content.Context
import android.content.pm.FeatureInfo
import android.content.pm.PackageManager
import android.os.Build
import dev.brahmkshatriya.echo.common.clients.ExtensionClient
import dev.brahmkshatriya.echo.common.models.ExtensionType
import dev.brahmkshatriya.echo.common.models.ImageHolder.Companion.toImageHolder
import dev.brahmkshatriya.echo.common.models.ImportType
import dev.brahmkshatriya.echo.common.models.Metadata
import dev.brahmkshatriya.echo.extensions.exceptions.ExtensionLoadException
import dev.brahmkshatriya.echo.extensions.exceptions.ExtensionLoaderException
import dev.brahmkshatriya.echo.extensions.exceptions.NotAnExtensionException
import dev.brahmkshatriya.echo.utils.ShaUtils.getSha256
import kotlinx.coroutines.CancellationException
import java.io.File

class ExtensionParser(
    private val context: Context,
) {

    fun getAllDynamically(
        type: ImportType,
        map: MutableMap<String, Pair<String, Result<Pair<Metadata, Lazy<ExtensionClient>>>>>,
        files: List<File>
    ): List<Result<Pair<Metadata, Lazy<ExtensionClient>>>> {
        val new = files.associate {
            val sha = runCatching { getSha256(it) }.getOrNull().orEmpty()
            val entry = map[it.absolutePath]
            val value = if (entry != null && entry.first == sha) entry
            else sha to parse(it, type)
            it.absolutePath to value
        }
        map.clear()
        map.putAll(new)
        return map.values.map { it.second }
    }

    private fun parse(source: File, importType: ImportType) = runCatching {
        runCatching {
            val metadata = parseManifest(source, importType)
            // The class-load/instantiate step is deferred to first use. Wrap its failure with the
            // extension's identity so a load error (e.g. NoClassDefFoundError from an ABI break)
            // surfaces as an accurate "Failed to load <name>: <cause>" instead of a raw LinkageError
            // that ExceptionUtils would otherwise mislabel. CancellationException passes through.
            val lazy = lazy {
                runCatching { loadFrom(metadata) }.getOrElse {
                    if (it is CancellationException) throw it
                    throw ExtensionLoadException(metadata.name, metadata.id, metadata.className, it)
                }
            }
            metadata to lazy
        }.getOrElse {
            throw ExtensionLoaderException(javaClass.simpleName, source.toString(), it)
        }
    }


    // A file that is not an extension throws NotAnExtensionException, never an NPE or NoSuchElementException
    // (Crashlytics 581dfb96: reqFeatures!! on an APK with no <uses-feature>, picked in the install sheet). The
    // sheet shows "Not a valid extension file" for that type and reports everything else; see the exception.
    fun parseManifest(file: File, importType: ImportType): Metadata {
        val packageInfo =
            context.packageManager.getPackageArchiveInfo(file.absolutePath, PACKAGE_FLAGS)
                ?: throw NotAnExtensionException("Failed to get package info for ${file.absolutePath}")
        val metadata = packageInfo.applicationInfo?.metaData
            ?: throw NotAnExtensionException("No metadata in ${packageInfo.packageName}")
        val type = packageInfo.reqFeatures?.toExtensionType()
            ?: throw NotAnExtensionException("No extension feature in ${packageInfo.packageName}")
        fun getOrNull(key: String) = metadata.getString(key)?.takeIf { it.isNotBlank() }
        fun get(key: String) = getOrNull(key)
            ?: throw NotAnExtensionException("$key not found in Metadata for ${packageInfo.packageName}")
        return Metadata(
            path = file.absolutePath,
            preservedPackages = getOrNull("preserved_packages")
                .orEmpty().split(",").mapNotNull { it.trim().ifEmpty { null } },
            className = get("class"),
            importType = importType,
            type = type,
            id = get("id"),
            version = get("version"),
            icon = getOrNull("icon_url")?.toImageHolder(),
            name = get("name"),
            description = get("description"),
            author = get("author"),
            authorUrl = getOrNull("author_url"),
            repoUrl = getOrNull("repo_url"),
            updateUrl = getOrNull("update_url"),
            isEnabled = metadata.getBoolean("enabled", true)
        )
    }

    private fun loadFrom(metadata: Metadata): ExtensionClient {
        val dexLoader = DexLoader(metadata, context)
        val clazz = dexLoader.loadClass(metadata.className)
        return clazz.getConstructor().newInstance() as ExtensionClient
    }

    companion object {

        @Suppress("Deprecation")
        val PACKAGE_FLAGS = PackageManager.GET_CONFIGURATIONS or
                PackageManager.GET_META_DATA or
                PackageManager.GET_SIGNATURES or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else 0

        const val FEATURE = "dev.brahmkshatriya.echo."
        private fun Array<FeatureInfo>.toExtensionType(): ExtensionType? {
            val feature = firstOrNull { it.name?.startsWith(FEATURE) == true } ?: return null
            val type = feature.name.substringAfter(FEATURE)
            return ExtensionType.entries.firstOrNull { it.feature == type }
        }


    }
}