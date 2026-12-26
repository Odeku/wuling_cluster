package org.wulingcluster.sdk;

import android.view.Surface;
import org.wulingcluster.sdk.LayerSpec;

interface IClusterVideoService {
    /**
     * 申请一个外部视频合成层，返回零拷贝 Android Surface。
     * 第三方 App 可通过 Presentation / VirtualDisplay / MediaCodec / Canvas 向该 Surface 绘制画面。
     */
    Surface openVideoLayer(in LayerSpec spec);

    /** 更新图层参数。zIndex 只影响通道内的顺序，切换通道需要重新申请图层。 */
    boolean updateVideoLayer(in LayerSpec spec);

    /** 关闭并释放指定外部视频图层 */
    void closeVideoLayer(String layerId);

    /** 查询当前已注册的全部外部视频图层描述 JSON */
    String listVideoLayersJson();

    /** Appended for wire compatibility. Release the Surface when its producer dies. */
    Surface openOwnedVideoLayer(in LayerSpec spec, IBinder owner);

    // Keep the five existing transactions and the LayerSpec parcel layout stable.
    const int CHANNEL_NORMAL = 0;
    const int CHANNEL_TOP = 1;

    /** 指定通道申请图层。旧接口默认使用 CHANNEL_NORMAL，CHANNEL_TOP 在主题之上。 */
    Surface openVideoLayerInChannel(in LayerSpec spec, IBinder owner, int channel);

    /** 仅查询协议能力。是否允许接入由申请图层时的身份和授权检查决定。 */
    boolean supportsVideoChannel(int channel);
}
