package frb.axeron.manager.ui.util

import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import frb.axeron.api.Axeron
import frb.axeron.api.AxeronFileService
import frb.axeron.server.IPluginChange
import frb.axeron.server.IPluginUi
import frb.axeron.server.PLUGIN_UI_TRANSACTION
import frb.axeron.shared.AxeronApiConstant.server.BINDER_DESCRIPTOR
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import java.io.InputStream

/** Optional extension, probed once per daemon. An older daemon can keep running. */
internal object PluginFiles {
    private var daemon: IBinder? = null
    private var extension: IPluginUi? = null
    private var legacy: AxeronFileService? = null

    @Synchronized
    private fun service(): IPluginUi? {
        val current = Axeron.getBinder() ?: return null
        if (current === daemon) return extension
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(BINDER_DESCRIPTOR)
            extension = if (current.transact(PLUGIN_UI_TRANSACTION, data, reply, 0)) {
                reply.readException()
                IPluginUi.Stub.asInterface(reply.readStrongBinder())
            } else null
            daemon = current
            legacy = null
            return extension
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    data class Header(
        val dirId: String, val name: String, val enabled: Boolean,
        val remove: Boolean, val hasWebUi: Boolean, val root: Boolean
    )

    fun header(id: String): Header? {
        if (id.isBlank() || id == "." || id == ".." || '/' in id || '\u0000' in id) return null
        val root = Axeron.getAxeronInfo().isRoot()
        val ui = service()
        if (ui != null) {
            val info = ui.webInfo(id) ?: return null
            return Header(id, info.getString("name", id), info.getBoolean("enabled"),
                info.getBoolean("remove"), info.getBoolean("web"), root)
        }
        val plugin = Axeron.getPluginById(id)?.takeIf { it.dirId == id } ?: return null
        return Header(id, plugin.prop.name, plugin.enabled, plugin.remove, plugin.hasWebUi, root)
    }

    @JvmStatic
    fun open(path: String): InputStream? {
        val ui = service()
        if (ui == null) {
            val fs = synchronized(this) {
                legacy ?: Axeron.newFileService()?.also { legacy = it }
            }
            return fs?.setFileInputStream(path)
        }
        val (reader, writer) = ParcelFileDescriptor.createPipe()
        var opened = false
        try {
            writer.use { opened = ui.openAsset(path, it) }
            return if (opened) ParcelFileDescriptor.AutoCloseInputStream(reader) else null
        } finally {
            if (!opened) reader.close()
        }
    }

    fun changes(paths: List<String>) = callbackFlow {
        val ui = service()
        if (ui == null) {
            close()
            return@callbackFlow
        }
        val listener = object : IPluginChange.Stub() {
            override fun changed(id: String) { trySend(id) }
        }
        ui.watch(paths.toTypedArray(), listener)
        awaitClose { runCatching { ui.unwatch(listener) } }
    }.flowOn(Dispatchers.IO)
}
