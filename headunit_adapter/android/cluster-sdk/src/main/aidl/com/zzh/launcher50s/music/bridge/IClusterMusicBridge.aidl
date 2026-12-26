package com.zzh.launcher50s.music.bridge;

import android.os.Bundle;
import com.zzh.launcher50s.music.bridge.IClusterMusicCallback;

interface IClusterMusicBridge {
    int getProtocolVersion();
    Bundle getSnapshot();
    void registerCallback(IClusterMusicCallback callback);
    void unregisterCallback(IClusterMusicCallback callback);
    byte[] getCoverBytes(long sourceEpoch, long trackRevision, long coverRevision);
}
