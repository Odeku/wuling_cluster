package org.wulingcluster.protocol

import org.wulingcluster.sdk.StandardVehicleState

/** XG10 has no capability bit for DRI. Only a matching MJPEG ACK proves decoding. */
enum class RestartSupport(val label: String) {
    UNKNOWN("待驻车验证"),
    PROBING("等待解码回执"),
    ACCEPTED("已确认"),
    DISABLED("常规编码");

    fun permits(s: StandardVehicleState): Boolean =
        s.modelId == "F510S" &&
            s.screenWidth == 1280 &&
            s.screenHeight == 480 &&
            (this == ACCEPTED || this == UNKNOWN && s.gear == "P" && s.speedKmh == 0)
}

/** Access under the adapter monitor only. A NACK or timeout latches the safe path. */
internal class RestartProbe {
    var status = RestartSupport.UNKNOWN
        private set

    private var firstSeq: Int? = null
    private var since = 0L
    private var inSession: Int? = null

    fun connected() {
        // A broken socket while testing is not a reason to keep probing on reconnect.
        if (status != RestartSupport.DISABLED) {
            status =
                if (status == RestartSupport.PROBING) RestartSupport.DISABLED
                else RestartSupport.UNKNOWN
        }
        inSession = null
        firstSeq = null
    }

    fun sent(session: Int, seq: Int, now: Long) {
        inSession = session
        if (status == RestartSupport.UNKNOWN) {
            status = RestartSupport.PROBING
            firstSeq = seq
            since = now
        }
    }

    fun acknowledge(session: Int, seq: Int, error: Int) {
        if (session != inSession) return
        if (
            error == Xg10Protocol.ERR_DECODE_FAIL ||
                error == Xg10Protocol.ERR_BAD_FRAME ||
                error == Xg10Protocol.ERR_UNSUPPORTED
        ) {
            status = RestartSupport.DISABLED
        } else if (status == RestartSupport.PROBING && seq == firstSeq) {
            status =
                if (error == Xg10Protocol.ERR_OK) RestartSupport.ACCEPTED
                else RestartSupport.DISABLED
        }
    }

    fun expire(now: Long, active: Int?): Boolean {
        if (status != RestartSupport.PROBING || now - since < 800L) return false
        status = RestartSupport.DISABLED
        return inSession == active
    }
}
