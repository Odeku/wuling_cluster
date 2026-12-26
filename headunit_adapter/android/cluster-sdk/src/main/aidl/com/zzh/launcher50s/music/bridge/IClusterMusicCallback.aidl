package com.zzh.launcher50s.music.bridge;

import android.os.Bundle;

interface IClusterMusicCallback {
    oneway void onStateChanged(in Bundle stateBundle);
    oneway void onLyricsChanged(long sourceEpoch, long trackRevision, long lyricsRevision, in long[] lineTimesMs, in String[] lineTexts);
}
