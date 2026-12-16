package frb.axeron.server

import java.io.File
import java.io.IOException

/** PathHelper supplies a relative Android path. Binder clients send absolute paths. */
internal class PluginAssets(directory: File) {
    val base = directory.absoluteFile
    data class Header(val name: String, val enabled: Boolean, val remove: Boolean, val web: Boolean)

    fun checked(path: String): File? {
        if (!path.startsWith(base.path + "/") || '\u0000' in path) return null
        val file = File(path)
        return try { file.takeIf { it.canonicalFile == it } } catch (_: IOException) { null }
    }

    // Keep this separate from PluginInfo. The complete API must still report
    // the real folder size when a plugin asks for moduleInfo().
    fun header(id: String): Header? {
        if (id.isBlank() || '/' in id || id == "." || id == "..") return null
        val dir = checked(File(base, id).path) ?: return null
        val prop = checked(File(dir, "module.prop").path)?.takeIf { it.isFile } ?: return null
        var moduleId = ""
        var name = ""
        try {
            prop.forEachLine { line ->
                val split = line.indexOf('=')
                if (split > 0) when (line.substring(0, split).trim()) {
                    "id" -> moduleId = line.substring(split + 1).trim()
                    "name" -> name = line.substring(split + 1).trim()
                }
            }
        } catch (_: IOException) {
            return null
        }
        if (moduleId != id) return null
        return Header(name.ifBlank { id }, !File(dir, "disable").exists(),
            File(dir, "remove").exists(), checked(File(dir, "webroot/index.html").path)?.isFile == true)
    }
}
