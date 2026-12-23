package com.wuling.cluster.sdk;

import com.wuling.cluster.sdk.IClusterDataCallback;

interface IClusterDataService {
    /** 订阅开放数据通道：topicMask 位图见 ClusterTopics，maxHz 为推送限频（1..20） */
    boolean subscribe(String clientPackage, int topicMask, int maxHz, IClusterDataCallback callback);

    /** 取消订阅 */
    void unsubscribe(IClusterDataCallback callback);

    /** 同步获取最新归一化车况 JSON 快照 */
    String getLatestStateJson();

    /** 获取当前已识别车型 ID（如 "F510S"）与屏幕规格 JSON */
    String getDeviceInfoJson();
}
