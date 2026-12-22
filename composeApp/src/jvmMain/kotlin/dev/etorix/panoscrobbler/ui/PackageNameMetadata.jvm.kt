package dev.etorix.panoscrobbler.ui

import dev.etorix.panoscrobbler.utils.PlatformStuff

actual object PackageNameMetadata {
    actual val PackageName.englishLabel: String? get() = PlatformStuff.loadApplicationLabel(this.packageName)
    actual val PackageName.version: String? get() = null
}