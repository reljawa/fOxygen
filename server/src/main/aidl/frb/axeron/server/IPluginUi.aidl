package frb.axeron.server;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import frb.axeron.server.IPluginChange;

interface IPluginUi {
    Bundle webInfo(String id);
    boolean openAsset(String path, in ParcelFileDescriptor writer);
    void watch(in String[] paths, IPluginChange listener);
    void unwatch(IPluginChange listener);
}
