package org.wulingcluster.sdk;

import android.view.Surface;
import org.wulingcluster.sdk.LayerSpec;

interface IClusterVideoService {
    /**
     * 申请一个外部视频合成层，返回零拷贝 Android Surface。
     * 第三方 App 可通过 Presentation / VirtualDisplay / MediaCodec / Canvas 向该 Surface 绘制画面。
     */
    Surface openVideoLayer(in LayerSpec spec);

    /** 运行中动态调整图层位置、大小、层级、透明度或圆角 */
    boolean updateVideoLayer(in LayerSpec spec);

    /** 关闭并释放指定外部视频图层 */
    void closeVideoLayer(String layerId);

    /** 查询当前已注册的全部外部视频图层描述 JSON */
    String listVideoLayersJson();

    /** Appended for wire compatibility. Release the Surface when its producer dies. */
    Surface openOwnedVideoLayer(in LayerSpec spec, IBinder owner);
}
