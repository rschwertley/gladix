package dev.brahmkshatriya.echo.extensions.exceptions

/**
 * The file is not a readable Gladix extension: no package info, no metadata, no extension feature, or a required
 * metadata key missing. Thrown by ExtensionParser.parseManifest. A user mistake, not a defect, so the install sheet
 * (ExtensionInstallerBottomSheet.onViewCreated) shows a message for it and does not report it; every other parse
 * failure is still reported.
 */
class NotAnExtensionException(reason: String) : Exception(reason)
