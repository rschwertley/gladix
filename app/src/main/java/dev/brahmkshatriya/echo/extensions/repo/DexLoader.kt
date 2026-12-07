package dev.brahmkshatriya.echo.extensions.repo

import android.content.Context
import android.os.Build
import dalvik.system.DexClassLoader
import dev.brahmkshatriya.echo.common.models.ExtensionType
import dev.brahmkshatriya.echo.common.models.Metadata
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.util.zip.ZipFile

class DexLoader(
    metadata: Metadata,
    context: Context,
    librarySearchPath: String =
        unloadLibraries(metadata, File(context.cacheDir, "libs")).absolutePath
) : DexClassLoader(
    metadata.path, context.cacheDir.absolutePath, librarySearchPath, context.classLoader
) {

    /** [2026-12-06] Whose code this loader holds, for ExtensionCrashGuard: an uncaught crash is blamed on the extension by this. */
    data class Owner(val type: ExtensionType, val id: String, val name: String)

    val owner = Owner(metadata.type, metadata.id, metadata.name)

    init {
        synchronized(loaders) {
            loaders.removeAll { it.get() == null }
            loaders.add(WeakReference(this))
        }
    }

    /**
     * [2026-12-06] True only if THIS loader defined [className]. A class it found through its parent (Gladix's own classes,
     * androidx, a library Gladix ships) belongs to Gladix and does not count; nor does a class not loaded yet.
     */
    fun defines(className: String): Boolean = findLoadedClass(className)?.classLoader === this

    private val preservedPackages = metadata.preservedPackages
    override fun loadClass(name: String?, resolve: Boolean): Class<*> {
        if (name != null && preservedPackages.any { name.startsWith(it) }) {
            val loadedClass = classMap[name]?.get()
            if (loadedClass != null) return loadedClass
            val clazz = super.loadClass(name, resolve)
            classMap[name] = WeakReference(clazz)
            return clazz
        }
        return super.loadClass(name, resolve)
    }

    companion object {
        private val classMap = mutableMapOf<String, WeakReference<Class<*>>>()

        // [2026-12-06] Every live extension loader, weakly held so a dropped extension's loader can still be collected.
        private val loaders = mutableListOf<WeakReference<DexLoader>>()

        /** [2026-12-06] The extension whose own loader defined [className], or null (Gladix's code, a built-in, or not loaded). */
        fun ownerOf(className: String): Owner? {
            val live = synchronized(loaders) { loaders.mapNotNull { it.get() } }
            return live.firstOrNull { runCatching { it.defines(className) }.getOrDefault(false) }?.owner
        }

        private fun unloadLibraries(
            metadata: Metadata, libFolder: File
        ): File {
            val targetAbi = Build.SUPPORTED_ABIS.first()
            if (!libFolder.exists()) libFolder.mkdirs()
            val libs = File(libFolder, metadata.id)
            val version = File(libs, "version.txt")
            if (version.exists() && version.readText() == metadata.version) return libs
            libs.deleteRecursively()
            extractLibsFromApk(metadata.path, targetAbi, libs).getOrThrow()
            version.writeText(metadata.version)
            return libs
        }

        private fun extractLibsFromApk(
            apkPath: String, targetAbi: String, outputFolder: File
        ) = runCatching {
            outputFolder.mkdirs()
            val apkFile = ZipFile(apkPath)
            val extractedFiles = mutableListOf<File>()
            apkFile.entries().iterator().forEach { entry ->
                if (entry.name.startsWith("lib/$targetAbi/") && entry.name.endsWith(".so")) {
                    val fileName = entry.name.substringAfterLast("/")
                    val outputFile = File(outputFolder, fileName)
                    apkFile.getInputStream(entry).use { input ->
                        FileOutputStream(outputFile).use { output ->
                            input.copyTo(output)
                        }
                    }
                    extractedFiles.add(outputFile)
                }
            }
            apkFile.close()
            extractedFiles
        }
    }

}