package com.wuling.cluster.sdk;

oneway interface IClusterDataCallback {
    /** 归一化标准车况 JSON 推送（含车速/功率/电量/挡位/胎压/故障灯/显示状态等） */
    void onVehicleStateJson(String stateJson);

    /** 方向盘分页键事件：direction=1 下翻，-1 上翻 */
    void onPageKeyEvent(int prevPage, int newPage, int direction);

    /** 仪表连接与机型识别状态变更 */
    void onConnectionChanged(boolean port10010Connected, boolean port10011Connected, String modelId);
}
